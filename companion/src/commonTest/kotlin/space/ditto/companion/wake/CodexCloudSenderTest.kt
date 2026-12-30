package space.ditto.companion.wake

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Stands in for `codex resume --cloud`: [typed] gets what is written and may answer with [draw]. */
private class FakeTerminal(private val typed: FakeTerminal.(String) -> Unit) : TerminalProcess {
    override val output = Channel<ByteArray>(Channel.UNLIMITED)
    val written = mutableListOf<String>()
    var killed = false

    /** Shows [lines] and nothing else. */
    fun draw(vararg lines: String) {
        output.trySend(("\u001b[H\u001b[2J" + lines.joinToString("\r\n")).encodeToByteArray())
    }

    override fun write(text: String) {
        written += text
        typed(text)
    }

    override fun kill() {
        killed = true
        output.close()
    }
}

private const val THREAD = "0190aaaa-bbbb-7ccc-8ddd-eeeeffff0000"
private const val FIELD = "› Ask Codex to do anything"
private const val LOADED = "model high · /workspace"
private const val WORKING = "• Working (12s • esc to interrupt)"

class CodexCloudSenderTest {
    private fun wake(session: String = THREAD) =
        Delivery("w_9", "demo-robot", "pc-test", "codex-cloud", "pending", session, "wake w_9 for demo-robot.\nBEGIN w_9\n\u001b[A\ttext\nEND w_9", "")

    private val busy = { FakeProcess { null }.also { it.lines.close() } }
    private val free = {
        FakeProcess { null }.also {
            it.lines.trySend("""{"type":"thread.started"}""")
            it.lines.trySend("""{"type":"turn.started"}""")
        }
    }
    private val terminals = mutableListOf<FakeTerminal>()
    private val starts = mutableListOf<List<String>>()
    private val logged = mutableListOf<String>()

    private fun sender(processes: FakePlatform, exe: String? = "codex.exe", typed: FakeTerminal.(String) -> Unit = {}) = CodexCloudSender(
        processes,
        { program, args, dir ->
            starts += listOf(program) + args + dir
            FakeTerminal(typed).also { terminals += it }
        },
        { exe },
        { "empty" },
        { logged += it },
    )

    private fun TestScope.sending(sender: CodexCloudSender) = async { runCatching { sender.send(wake()) } }.also { runCurrent() }

    @Test
    fun anIdleThreadGetsATurnWithoutATerminal() = runTest {
        val platform = FakePlatform { free() }
        sender(platform).send(wake())
        assertEquals(
            listOf("exec", "--cloud", "--json", "--skip-git-repo-check", "resume", "--", THREAD, wake().digest),
            platform.started.single().second,
        )
        assertTrue(platform.processes.single().killed)
        assertTrue(starts.isEmpty())
    }

    @Test
    fun aBusyThreadGetsTheTextInItsRunningTurn() = runTest {
        val sending = sending(sender(FakePlatform { busy() }) { if (it == "\r") draw(WORKING, "• Messages to be submitted after next tool call", "↳ wake w_9", FIELD) else draw(WORKING, "› $it") })
        assertEquals(listOf("codex.exe", "resume", "--cloud", "--no-alt-screen", THREAD, "empty"), starts.single())
        val terminal = terminals.single()
        terminal.draw("Loading", FIELD)
        testScheduler.advanceTimeBy(3_000)
        assertTrue(terminal.written.isEmpty(), "nothing is typed before the running turn shows")
        terminal.draw(WORKING, FIELD)
        testScheduler.advanceTimeBy(500)
        assertEquals(listOf("wake w_9 for demo-robot. BEGIN w_9 [A text END w_9"), terminal.written, "one line without key presses")
        testScheduler.advanceTimeBy(5_000)
        assertEquals("\r", terminal.written.last())
        assertFalse(sending.isCompleted, "still pending in the program")
        terminal.draw("› wake w_9 for demo-robot.", WORKING, FIELD)
        testScheduler.advanceTimeBy(900)
        assertFalse(terminal.killed)
        testScheduler.advanceTimeBy(200)
        assertTrue(sending.await().isSuccess)
        assertTrue(terminal.killed)
    }

    @Test
    fun nothingIsTypedWhileCodexAsksSomething() = runTest {
        val sending = sending(sender(FakePlatform { busy() }))
        terminals.single().draw(WORKING, "Would you like to run the following command?", "› 1. Yes, proceed (y)")
        assertTrue("shows a question" in sending.await().exceptionOrNull()?.message.orEmpty())
        assertTrue(terminals.single().written.isEmpty())
    }

    @Test
    fun aQuestionThatComesUpWhileTypingGetsNoEnter() = runTest {
        val sending = sending(sender(FakePlatform { busy() }) { draw(WORKING, "Would you like to run the following command?") })
        terminals.single().draw(WORKING, FIELD)
        assertTrue("nothing was sent" in sending.await().exceptionOrNull()?.message.orEmpty())
        assertFalse("\r" in terminals.single().written)
    }

    @Test
    fun aTurnThatEndsInBetweenIsFollowedByANewOne() = runTest {
        var tries = 0
        val platform = FakePlatform { if (tries++ == 0) busy() else free() }
        val sending = sending(sender(platform))
        terminals.single().draw("done", FIELD)
        assertTrue(sending.await().isSuccess)
        assertEquals(2, platform.started.size)
        assertTrue(terminals.single().written.isEmpty())
    }

    @Test
    fun aWakeTheRobotHasReadHasArrivedWhateverTheScreenShows() = runTest {
        val sender = sender(FakePlatform { busy() })
        val sending = sending(sender)
        sender.withdraw(wake())
        assertTrue(sending.await().isSuccess)
        assertTrue(terminals.single().killed)
    }

    @Test
    fun aFailureSaysWhatToDoAndNeverWhatWasOnTheScreen() = runTest {
        suspend fun failure(typed: FakeTerminal.(String) -> Unit = {}, act: FakeTerminal.() -> Unit): String {
            val sending = sending(sender(FakePlatform { busy() }, typed = typed))
            terminals.last().act()
            val problem = sending.await().exceptionOrNull() as WakeFailed
            assertTrue(terminals.last().killed)
            assertFalse("secret" in problem.message.orEmpty() || logged.any { "secret" in it })
            return problem.message.orEmpty()
        }
        assertTrue("does not know this thread" in failure { draw("secret Failed to resume session from thread x"); output.close() })
        assertTrue("not signed in" in failure { draw("secret", "> 1. Sign in with ChatGPT") })
        assertTrue("closed before" in failure { draw("secret"); output.close() })
        assertTrue(
            "may have arrived" in failure({ if (it == "\r") draw("secret", "Queued follow-up inputs", FIELD) else draw(WORKING, "› $it") }) { draw(WORKING, FIELD) },
        )
    }

    @Test
    fun aTextThatMayHaveArrivedIsLookedForBeforeItIsSentAgain() = runTest {
        suspend fun starts(vararg shown: String): Pair<Int, Result<Unit>> {
            var tries = 0
            val platform = FakePlatform { if (tries++ > 0) free() else FakeProcess { null }.also { it.lines.trySend("""{"type":"thread.started"}"""); it.lines.close() } }
            val sending = sending(sender(platform))
            terminals.last().draw(*shown)
            return sending.await().let { platform.started.size to it }
        }
        assertEquals(1 to Result.success(Unit), starts("› wake w_9 for demo-robot.", FIELD, LOADED))
        assertEquals(1 to Result.success(Unit), starts("› wake w_9 for demo-robot.", FIELD), "without the line below the field")
        val (count, unsure) = starts("Loading", FIELD)
        assertEquals(1, count)
        assertTrue("may have arrived" in unsure.exceptionOrNull()?.message.orEmpty())
        val archived = starts("Cloud conversation x is archived.").second.exceptionOrNull()?.message.orEmpty()
        assertTrue("is archived" in archived)
    }

    @Test
    fun aTextTheThreadRefusedIsSentAgainOnce() = runTest {
        var tries = 0
        val platform = FakePlatform { if (tries++ > 0) free() else FakeProcess { null }.also { it.lines.trySend("""{"type":"thread.started"}"""); it.lines.close() } }
        val sending = sending(sender(platform))
        terminals[0].draw("› an older message", FIELD, LOADED)
        testScheduler.advanceTimeBy(5_100)
        testScheduler.runCurrent()
        terminals[1].draw("› an older message", FIELD, LOADED) // no running turn to join either
        assertTrue(sending.await().isSuccess)
        assertEquals(2, platform.started.size)
        assertTrue(terminals.all { it.killed && it.written.isEmpty() })
    }

    @Test
    fun nothingStartsWithoutCodexOrAThread() = runTest {
        val platform = FakePlatform { free() }
        for (session in listOf("", "--flag x")) assertFailsWith<WakeFailed> { sender(platform).send(wake(session)) }
        assertTrue("not found" in assertFailsWith<WakeFailed> { sender(platform, exe = null).send(wake()) }.message.orEmpty())
        assertTrue(platform.started.isEmpty())
    }

    @Test
    fun theScreenIsTheSameWhereverItsBytesAreSplit() {
        val bytes = "old line\u001b[2J\u001b]0;a title\u0007\u001b[1;3H\u001b[38;5;4mMess\u001b[0mage \u001b(B…\u001b[3Csent\u001b]8;;https://x.test\u001b\\ now\r\ngone\u001b[2K\u001b[1Gnew\r\n1\r\n2\u001b[3;4r\u001b[3;1H\u001b[Mx"
            .encodeToByteArray()
        for (split in 0..bytes.size) {
            val screen = TerminalScreen(40, 5)
            screen.add(bytes.copyOf(split))
            screen.add(bytes.copyOfRange(split, bytes.size))
            assertEquals("  Message …   sent now\nnew\nx", screen.toString(), "split at $split")
        }
    }

    @Test
    fun theScreenScrollsAndWrapsLikeATerminal() {
        val screen = TerminalScreen(4, 3)
        screen.add("abcdef\r\n1\r\n2".encodeToByteArray())
        assertEquals("ef\n1\n2", screen.toString())
        assertTrue("ef 1" in screen)
        screen.add("\u001b[H\u001bMtop\u001b[2;1H\u001b[1@\u001b[3;1H\u001b[1P".encodeToByteArray())
        assertEquals("top\n ef\n", screen.toString() + if (screen.toString().count { it == '\n' } == 1) "\n" else "")
    }
}
