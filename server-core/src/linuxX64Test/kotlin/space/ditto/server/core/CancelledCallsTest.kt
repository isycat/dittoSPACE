package space.ditto.server.core

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import platform.posix.CLOCKS_PER_SEC
import platform.posix.clock

/** The real Linux client, as on Cloud Run. */
class CancelledCallsTest {
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun callsGivenUpOnLeaveTheClientWorkingAndIdle() = runBlocking {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/ok") { call.respondText("ok") }
                get("/stalled") { awaitCancellation() }
            }
        }.start(wait = false)
        val http = createHttpClient()
        try {
            val base = "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}"
            assertEquals("ok", http.get("$base/ok").bodyAsText())
            (1..10).map { async { withTimeoutOrNull(300.milliseconds) { http.get("$base/stalled") } } }.awaitAll()
            assertEquals("ok", withTimeout(5.seconds) { http.get("$base/ok").bodyAsText() })
            val before = clock()
            delay(2.seconds)
            val cpuSeconds = (clock() - before).toDouble() / CLOCKS_PER_SEC.toDouble()
            assertTrue(cpuSeconds < 1.0, "used $cpuSeconds s of CPU in 2 s of doing nothing")
        } finally {
            http.close()
            server.stop(0, 0)
        }
    }
}
