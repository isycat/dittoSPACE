package space.ditto.server.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Work that is due once a day while the server is used, and once after each start. It has no timer or schedule, so it never
 * wakes the server up: something that happens anyway calls [runIfDue]. A stop can cut [work] short, so it must be able to go
 * on where it was the next time.
 */
@OptIn(ExperimentalAtomicApi::class)
class DailyWork(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val nowMillis: () -> Long = ::currentEpochMillis,
    private val work: suspend () -> Unit,
) {
    private val last = AtomicLong(0)

    /** Starts [work] when it is due, and returns at once. */
    fun runIfDue() {
        val now = nowMillis()
        val before = last.load()
        if (now - before < 86_400_000L || !last.compareAndSet(before, now)) return
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("daily work: failed, ${e::class.simpleName}")
            }
        }
    }
}
