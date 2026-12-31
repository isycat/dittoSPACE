package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.reports.BugReportRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Visitor, outer proxy (198.51.100.x), content network (203.0.113.x), server. */
class ClientAddressTest {
    private val setting = "203.0.113.0/24=Fastly-Client-IP, 198.51.100.0/24=X-Outer, 2001:db8:1::/48=X-Outer"

    /** Whether two reports in a row were taken, each given as the headers it came with. */
    private fun bothTaken(trusted: String, first: Map<String, String>, second: Map<String, String>): Boolean {
        var taken = false
        testApplication {
            val ac = AccessControl()
            val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
            backlog.createProject("Example", "EX")
            application {
                configureCoreServer(CoreServerConfig(trustedProxies = TrustedProxies.of(trusted)))
                routing { BugReportRoutes(SessionVerifier { null }, backlog, InMemoryImageStore(), ac, nowMillis = { 1_800_000_000_000L }).install(this) }
            }
            assertEquals(HttpStatusCode.Created, client.stage(first))
            taken = client.stage(second) == HttpStatusCode.Created
        }
        return taken
    }

    private suspend fun HttpClient.stage(headers: Map<String, String>) = post("/api/reports/stage") {
        headers.forEach { (name, value) -> header(name, value) }
        contentType(ContentType.Application.Json)
        setBody("""{"project":"example","title":"It broke"}""")
    }.status

    private fun through(visitor: String, outer: String = "198.51.100.7") =
        mapOf("X-Outer" to visitor, "Fastly-Client-IP" to outer, "X-Forwarded-For" to "$outer, 203.0.113.9")

    @Test
    fun visitorsBehindTwoProxiesShareALimitUntilTheProxiesAreNamed() {
        val (a, b) = through("192.0.2.1") to through("192.0.2.2")
        assertEquals(false, bothTaken("", a, b), "without the setting they share it")
        assertEquals(true, bothTaken(setting, a, b))
        assertEquals(false, bothTaken(setting, a, through("192.0.2.1", outer = "198.51.100.8")), "one visitor, two ways in")
        assertEquals(true, bothTaken(setting, a, through("2001:db8:9::1", outer = "2001:db8:1::5")))
        // Straight to the content network, without the outer proxy.
        assertEquals(true, bothTaken(setting, through("x", outer = "192.0.2.3"), through("x", outer = "192.0.2.4")))
    }

    @Test
    fun aHeaderSomebodyMadeUpChangesNothing() {
        // Past all proxies: the front end adds the real address last.
        fun direct(claim: String) = mapOf("X-Outer" to claim, "Fastly-Client-IP" to "198.51.100.7", "X-Forwarded-For" to "$claim, 203.0.113.9, 192.0.2.50")
        assertEquals(false, bothTaken(setting, direct("192.0.2.1"), direct("192.0.2.2")))
        // Past the outer one only.
        assertEquals(false, bothTaken(setting, through("192.0.2.1", outer = "192.0.2.60"), through("192.0.2.2", outer = "192.0.2.60")))
        // A header that is missing or no address: they share the proxy's own.
        assertEquals(false, bothTaken(setting, through("one"), through("two")))
    }

    @Test
    fun withoutTheSettingTheContentNetworksHeaderCounts() {
        assertEquals(true, bothTaken("", through("x", outer = "192.0.2.3"), through("x", outer = "192.0.2.4")))
        assertEquals(false, bothTaken("", mapOf("X-Forwarded-For" to "192.0.2.1, 192.0.2.9"), mapOf("X-Forwarded-For" to "192.0.2.2, 192.0.2.9")))
    }

    @Test
    fun addressesAndSettingsAreReadStrictly() {
        fun hex(text: String) = TrustedProxies.parseIp(text)?.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        assertEquals("c0000201", hex("192.0.2.1"))
        assertEquals("c0000201", hex("::ffff:192.0.2.1"))
        assertEquals("20010db8000000000000000000000001", hex("2001:DB8::1"))
        assertEquals("20010db8000000000000000000000000", hex("2001:db8::"))
        assertEquals("00000000000000000000000000000001", hex("::1"))
        assertEquals("0064ff9b0000000000000000c0000201", hex("64:ff9b::192.0.2.1"))
        assertEquals("00010002000300040005000600070008", hex("1:2:3:4:5:6:7:8"))
        for (wrong in listOf("", ":", ":::", "1::2::3", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7::8", "12345::", "g::", "192.0.2", "192.0.2.256", "192.0.2.1.5", "+1.0.0.1", "::1%eth0", "192.0.2.1:80")) {
            assertNull(hex(wrong), wrong)
        }
        assertNull(TrustedProxies.of(" , "))
        assertNotNull(TrustedProxies.of("203.0.113.0/24=A,2001:db8::/32=B"))
        for (wrong in listOf("203.0.113.0/24", "203.0.113.0=A", "0.0.0.0/0=A", "203.0.113.0/33=A", "example.com/24=A", "203.0.113.0/24=", "203.0.113.0/24=a b=c")) {
            assertFailsWith<IllegalArgumentException>(wrong) { TrustedProxies.of(wrong) }
        }
    }
}
