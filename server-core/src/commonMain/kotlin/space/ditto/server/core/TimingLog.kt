package space.ditto.server.core

import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One-line timing logs. They hold names, durations, error types and a [LoggedCause] only: never arguments,
 * message text, query strings or error messages, which can repeat what someone wrote.
 */
internal fun formatTiming(kind: String, name: String, took: Duration, outcome: String): String =
    "timing $kind ${name.map { if (it in ' '..'~') it else '?' }.joinToString("").take(120)} ${took.inWholeMilliseconds}ms $outcome"

/** An error that tells the log why it happened. */
interface LoggedCause {
    /** Fixed text from the code, never anything a person or robot sent. */
    val logCause: String
}

internal fun failure(e: Throwable): String =
    "failed ${e::class.simpleName}" + (e as? LoggedCause)?.let { " (${it.logCause})" }.orEmpty()

/** Runs [block] and logs how long it took. */
suspend fun <T> logTimed(kind: String, name: String, block: suspend () -> Result<T>): Result<T> {
    val started = TimeSource.Monotonic.markNow()
    var outcome = "cancelled"
    try {
        val result = block()
        outcome = result.exceptionOrNull()?.let(::failure) ?: "ok"
        return result
    } finally {
        println(formatTiming(kind, name, started.elapsedNow(), outcome))
    }
}

private val SLOW_CALL = 1.seconds

/** Logs outgoing calls that fail or take longer than a second, by host only. */
private val OutgoingTiming = createClientPlugin("OutgoingTiming") {
    on(Send) { request ->
        val started = TimeSource.Monotonic.markNow()
        val name = "${request.method.value} ${request.url.host}"
        try {
            val call = proceed(request)
            val took = started.elapsedNow()
            val status = call.response.status.value
            if (took >= SLOW_CALL || status >= 500) println(formatTiming("out", name, took, "status $status"))
            call
        } catch (e: Throwable) {
            println(formatTiming("out", name, started.elapsedNow(), "failed ${e::class.simpleName}"))
            throw e
        }
    }
}

internal fun HttpClientConfig<*>.installOutgoingTiming() {
    install(OutgoingTiming)
}

/** Runs [block] and logs a failure instead of passing it on. The caller being cancelled still ends it. */
suspend fun notifySafely(name: String, block: suspend () -> Unit) {
    val started = TimeSource.Monotonic.markNow()
    try {
        block()
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        println(formatTiming("notify", name, started.elapsedNow(), "failed ${e::class.simpleName}"))
    }
}
