package space.ditto.companion

import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.deleteFile
import space.ditto.server.core.fileExists
import space.ditto.server.core.readFileBytes
import space.ditto.server.core.writeFileBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse

/** Runs the real download (including 302 redirects like GitHub Releases) and swap against a local server in `build/tmp`. */
class SelfUpdateTest {
    @Test
    fun replacesAnOlderExeAndKeepsItAsPrev() = runBlocking {
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/releases/latest/download/{asset}") {
                    call.respondRedirect("/cdn/${call.parameters["asset"]}", permanent = false)
                }
                get("/cdn/{asset}") {
                    val body = DummyRelease.files["/${call.parameters["asset"]}"]
                    if (body == null) call.respond(HttpStatusCode.NotFound) else call.respondBytes(body)
                }
            }
        }.start(wait = false)
        val exe = "build/tmp/self-update-${currentEpochMillis()}.exe"
        val old = "old".encodeToByteArray()
        writeFileBytes(exe, old)
        try {
            val url = "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}/releases/latest/download"
            SelfUpdate.installNewer(url, exe, build = 200, publicKey = DummyRelease.KEY)
            assertContentEquals(old, readFileBytes(exe))

            SelfUpdate.installNewer(url, exe, build = 199, publicKey = DummyRelease.KEY)
            assertContentEquals(DummyRelease.exe, readFileBytes(exe))
            assertContentEquals(old, readFileBytes("$exe.prev"))
            assertFalse(fileExists("$exe.new"))
        } finally {
            server.stop(0, 0)
            deleteFile(exe)
            deleteFile("$exe.prev")
        }
    }
}
