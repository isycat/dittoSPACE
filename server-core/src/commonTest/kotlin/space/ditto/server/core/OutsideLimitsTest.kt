package space.ditto.server.core

import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.reports.BugReportRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What people from outside can cost is bounded, and nobody else is ever counted (DS-108). */
class OutsideLimitsTest {
    private val people = SessionVerifier { id ->
        if (id.isBlank()) null else MemberPrincipal(Member(id = id, role = if (id.startsWith("v")) "visitor" else "contributor"))
    }
    private var now = 1_800_000_000_000L

    private suspend fun HttpClient.report(who: String?, address: String, file: ByteArray? = null): HttpResponse {
        val staged = post("/api/reports/stage") {
            header("X-Forwarded-For", address)
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug","project":"alpha","title":"It broke"}""")
        }
        assertEquals(HttpStatusCode.Created, staged.status, staged.bodyAsText())
        val token = CoreJson.parseToJsonElement(staged.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        if (file != null) {
            val sent = post("/api/reports/stage/$token/files?name=log.bin") { contentType(ContentType.Application.OctetStream); setBody(file) }
            if (sent.status != HttpStatusCode.Created) return sent
        }
        return post("/api/reports/stage/$token/submit") {
            if (who != null) cookie("__session", who)
            header("X-Forwarded-For", address)
            contentType(ContentType.Application.Json)
            setBody("""{"type":"bug"}""")
        }.also { now += 31_000L }
    }

    private suspend fun backlog(ac: AccessControl) =
        BacklogService(InMemoryBacklogStore(), accessControl = ac).also { it.createProject("Alpha", "AL") }

    @Test
    fun reportsFromOutsideAreLimitedByPersonAndByAddressButNotTheTeams() = testApplication {
        val ac = AccessControl()
        val backlog = backlog(ac)
        val limits = OutsideLimits(OutsideNumbers(itemsPerHour = 2), nowMillis = { now })
        application { routing { BugReportRoutes(people, backlog, InMemoryImageStore(), ac, nowMillis = { now }, limits = limits).install(this) } }
        repeat(2) { assertEquals(HttpStatusCode.Created, client.report("vera", "10.0.0.1").status) }
        val refused = client.report("vera", "10.0.0.1")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertNotNull(refused.headers[HttpHeaders.RetryAfter])
        assertTrue("rate_limited" in refused.bodyAsText())
        repeat(2) { assertEquals(HttpStatusCode.Created, client.report(null, "10.0.0.2").status) }
        assertEquals(HttpStatusCode.TooManyRequests, client.report(null, "10.0.0.2").status)
        repeat(4) { assertEquals(HttpStatusCode.Created, client.report("sam", "10.0.0.3").status) }
    }

    @Test
    fun filesOfReportsAreLimitedForAllTogetherAndARefusedReportCanBeSentLater() = testApplication {
        val ac = AccessControl()
        val backlog = backlog(ac)
        val store = InMemoryImageStore()
        val limits = OutsideLimits(OutsideNumbers(storedBytesPerDayTogether = 150), nowMillis = { now })
        application { routing { BugReportRoutes(people, backlog, store, ac, nowMillis = { now }, limits = limits).install(this) } }
        assertEquals(HttpStatusCode.Created, client.report(null, "10.0.0.1", ByteArray(100)).status)
        assertEquals(HttpStatusCode.TooManyRequests, client.report("vera", "10.0.0.2", ByteArray(100)).status)
        assertEquals(HttpStatusCode.Created, client.report("sam", "10.0.0.3", ByteArray(100)).status, "sam")
        assertEquals(HttpStatusCode.Created, client.report("vera", "10.0.0.2").status, "without files")
        assertEquals(3, backlog.listItems("alpha", limit = 100).size, "items")
        now += 24 * 3_600_000L
        assertEquals(HttpStatusCode.Created, client.report("vera", "10.0.0.2", ByteArray(100)).status, "the next day")
    }

    @Test
    fun filesOfUnsentReportsAreLimitedTogether() = testApplication {
        val ac = AccessControl()
        val backlog = backlog(ac)
        val store = InMemoryImageStore()
        val limits = OutsideLimits(OutsideNumbers(stagedBytesPerHourTogether = 150), nowMillis = { now })
        application { routing { BugReportRoutes(people, backlog, store, ac, nowMillis = { now }, limits = limits).install(this) } }
        assertEquals(HttpStatusCode.Created, client.report("sam", "10.0.0.1", ByteArray(100)).status)
        assertEquals(HttpStatusCode.TooManyRequests, client.report("sam", "10.0.0.2", ByteArray(100)).status)
        assertTrue(store.list("feedback/").isEmpty(), "the refused file is still there")
    }

    @Test
    fun limitsForADayHoldOverARestart() = runTest {
        val ac = AccessControl()
        val backlog = backlog(ac)
        val usage = InMemoryOutsideUsage()
        // Items are dated by the real clock.
        fun started() = OutsideLimits(OutsideNumbers(itemsPerDay = 3, itemsPerDayTogether = 5, storedBytesPerDayTogether = 100), usage)
        suspend fun send(limits: OutsideLimits, who: String) {
            limits.item(who, who, backlog)
            backlog.createItem("alpha", "from $who", actorId = who, actorRole = "visitor")
        }
        started().let { limits -> repeat(3) { send(limits, "vera") } }
        assertFailsWith<OutsideRefusal> { send(started(), "vera") }
        repeat(2) { send(started(), "vic") }
        assertFailsWith<OutsideRefusal> { send(started(), "viola") }

        started().picture("vera", 80)
        assertFailsWith<OutsideRefusal> { started().picture("vic", 80) }
        started().picture("vic", 20)
    }

    @Test
    fun requestsAreCountedForPeopleFromOutsideOnly() = testApplication {
        val ac = AccessControl()
        val backlog = backlog(ac)
        val limits = OutsideLimits(OutsideNumbers(requestsPerMinute = 3, requestsPerHourTogether = 5), nowMillis = { now })
        val verifier = OutsideLimitedVerifier(people, limits, ac)
        application {
            configureCoreServer()
            routing { BacklogRoutes(verifier, backlog, ac, limits = limits).install(this) }
        }
        suspend fun ask(who: String) = client.get("/api/items?project=alpha") { cookie("__session", who) }
        repeat(3) { assertEquals(HttpStatusCode.OK, ask("vera").status) }
        val refused = ask("vera")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertNotNull(refused.headers[HttpHeaders.RetryAfter])
        // Two more fill what everybody from outside has together.
        repeat(2) { assertEquals(HttpStatusCode.OK, ask("vic").status) }
        assertEquals(HttpStatusCode.TooManyRequests, ask("vic").status)
        repeat(10) { assertEquals(HttpStatusCode.OK, ask("sam").status) }
        now += 3_600_001L
        assertEquals(HttpStatusCode.OK, ask("vera").status)
    }

    @Test
    fun downloadsAndPageHistoriesHaveALimitEach() = runTest {
        val limits = OutsideLimits(
            OutsideNumbers(downloadBytesPerDay = 100, downloadBytesPerDayTogether = 150, historiesPerHour = 1, historiesPerHourTogether = 2),
            nowMillis = { now },
        )
        limits.download("vera", 90)
        assertFailsWith<OutsideRefusal> { limits.download("vera", 20) }
        limits.download("vic", 60)
        assertFailsWith<OutsideRefusal> { limits.download("viola", 10) }
        limits.history("vera")
        assertFailsWith<OutsideRefusal> { limits.history("vera") }
        limits.history("vic")
        assertFailsWith<OutsideRefusal> { limits.history("viola") }
    }
}
