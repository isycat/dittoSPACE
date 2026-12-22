package space.ditto.server.core.updates

import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class CompanionUpdateRoutesTest {
    private val manifest = """{"version":"1","build":100,"files":{"windows-amd64":{"name":"100/a.exe","sha256":"00","size":3}}}"""
    private val objects = mutableMapOf(
        "latest.json" to manifest.encodeToByteArray(),
        "latest.json.sig" to "c2ln".encodeToByteArray(),
        "100/a.exe" to byteArrayOf(1, 2, 3),
        "secret.txt" to byteArrayOf(9),
    )

    @Test
    fun servesTheSignedBytesAndOnlyTheListedFile() = testApplication {
        application { routing { CompanionUpdateRoutes(objects::get).install(this) } }
        assertContentEquals(objects["latest.json"], client.get("/companion/update/latest.json").readRawBytes())
        assertContentEquals(objects["latest.json.sig"], client.get("/companion/update/latest.json.sig").readRawBytes())
        assertContentEquals(byteArrayOf(1, 2, 3), client.get("/companion/update/files/100/windows-amd64").readRawBytes())
        for (path in listOf("99/windows-amd64", "100/linux-amd64", "100/secret.txt", "100/..%2Fsecret.txt")) {
            assertEquals(HttpStatusCode.NotFound, client.get("/companion/update/files/$path").status, path)
        }
    }

    @Test
    fun anUnsignedReleaseIsNotServed() = testApplication {
        objects.remove("latest.json.sig")
        application { routing { CompanionUpdateRoutes(objects::get).install(this) } }
        assertEquals(HttpStatusCode.NotFound, client.get("/companion/update/latest.json").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/companion/update/files/100/windows-amd64").status)
    }

    @Test
    fun downloadsAreCappedPerHour() = testApplication {
        var now = 0L
        application { routing { CompanionUpdateRoutes(objects::get, nowMillis = { now }).install(this) } }
        suspend fun download() = client.get("/companion/update/files/100/windows-amd64").status
        repeat(CompanionUpdateRoutes.MAX_DOWNLOADS_PER_HOUR) { assertEquals(HttpStatusCode.OK, download()) }
        assertEquals(HttpStatusCode.TooManyRequests, download())
        now = 3_600_000L
        assertEquals(HttpStatusCode.OK, download())
    }
}
