package space.ditto.server.core

import io.ktor.client.request.cookie
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.Member
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.backlog.BacklogRoutes
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.backlog.InMemoryBacklogStore
import space.ditto.server.core.images.ImagesRoutes
import space.ditto.server.core.images.InMemoryImageStore
import space.ditto.server.core.profile.HandleChanger
import space.ditto.server.core.profile.InMemoryProfileStore
import space.ditto.server.core.profile.ProfileRoutes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VisitorHardeningTest {
    private val validPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private val verifier = SessionVerifier { token ->
        when (token) {
            "owner" -> MemberPrincipal(Member(id = "erin", name = "Erin", role = "owner"))
            "contrib" -> MemberPrincipal(Member(id = "alice", name = "Alice", role = "contributor"))
            "visitor" -> MemberPrincipal(Member(id = "guest", name = "Guest", role = "default"))
            else -> null
        }
    }

    @Test
    fun actorRateLimiterEnforcesCountByteQuotaAndWindowExpiry() = runTest {
        var now = 1_000_000L
        val limiter = ActorRateLimiter(windowMillis = 60_000L, maxCount = 2, maxBytes = 100L, nowMillis = { now })

        assertEquals(0L, limiter.tryAcquire("guest", 60L))
        assertEquals(0L, limiter.tryAcquire("guest", 30L))
        // Third call exceeds count limit
        assertTrue(limiter.tryAcquire("guest", 5L) > 0L)
        // Other actor unaffected
        assertEquals(0L, limiter.tryAcquire("other", 80L))
        // Exceeding byte limit for other actor
        assertTrue(limiter.tryAcquire("other", 30L) > 0L)

        // Advance past window -> quota resets
        now += 61_000L
        assertEquals(0L, limiter.tryAcquire("guest", 90L))
    }

    @Test
    fun untrustedItemCreationAndUploadsAreRateLimitedWhileContributorsAreNot() = testApplication {
        val ac = AccessControl()
        val backlog = BacklogService(InMemoryBacklogStore(), accessControl = ac)
        backlog.createProject("Alpha", "AL")
        val imageStore = InMemoryImageStore()
        var now = 10_000_000L

        val backlogRoutes = BacklogRoutes(
            verifier = verifier,
            service = backlog,
            accessControl = ac,
            untrustedHourlyItemLimiter = ActorRateLimiter(windowMillis = 3_600_000L, maxCount = 2, nowMillis = { now }),
            untrustedDailyItemLimiter = ActorRateLimiter(windowMillis = 86_400_000L, maxCount = 5, nowMillis = { now }),
        )
        val imageRoutes = ImagesRoutes(
            verifier = verifier,
            store = imageStore,
            nowMillis = { now },
            accessControl = ac,
            backlog = backlog,
            untrustedHourlyUploadLimiter = ActorRateLimiter(windowMillis = 3_600_000L, maxCount = 2, maxBytes = 32L, nowMillis = { now }),
            untrustedDailyUploadLimiter = ActorRateLimiter(windowMillis = 86_400_000L, maxCount = 5, maxBytes = 64L, nowMillis = { now }),
        )
        application {
            routing {
                backlogRoutes.install(this)
                imageRoutes.install(this)
            }
        }

        // Visitor hits item creation limit on 3rd item
        repeat(2) { i ->
            val r = client.post("/api/items/alpha") {
                cookie("__session", "visitor")
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Item $i"}""")
            }
            assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
        }
        val limitedItem = client.post("/api/items/alpha") {
            cookie("__session", "visitor")
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Item 2"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, limitedItem.status)
        assertNotNull(limitedItem.headers[HttpHeaders.RetryAfter])

        // Contributor is NOT limited by untrusted quota
        repeat(4) { i ->
            val r = client.post("/api/items/alpha") {
                cookie("__session", "contrib")
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Contrib $i"}""")
            }
            assertEquals(HttpStatusCode.Created, r.status)
        }

        // Visitor hits upload byte/count limit on 3rd 16-byte PNG (maxBytes=32)
        repeat(2) {
            val r = client.post("/api/images?project=alpha") {
                cookie("__session", "visitor")
                contentType(ContentType.Image.PNG)
                setBody(validPng)
            }
            assertEquals(HttpStatusCode.Created, r.status, r.bodyAsText())
        }
        val limitedUpload = client.post("/api/images?project=alpha") {
            cookie("__session", "visitor")
            contentType(ContentType.Image.PNG)
            setBody(validPng)
        }
        assertEquals(HttpStatusCode.TooManyRequests, limitedUpload.status)
        assertNotNull(limitedUpload.headers[HttpHeaders.RetryAfter])

        // Contributor is NOT limited by untrusted upload quota
        repeat(3) {
            val r = client.post("/api/images?project=alpha") {
                cookie("__session", "contrib")
                contentType(ContentType.Image.PNG)
                setBody(validPng)
            }
            assertEquals(HttpStatusCode.Created, r.status)
        }
    }

    @Test
    fun newMemberAndHandleChangeCannotClaimARobotsId() = testApplication {
        val ac = AccessControl()
        ac.setAllRobotsProvider { listOf("alpha-claude", "old-bot-alias") }
        val members = mutableListOf(
            Member(id = "erin", name = "Erin", role = "owner", google = "erin@example.com"),
            Member(id = "alice", name = "Alice", role = "contributor", google = "alice@example.com"),
        )
        val profileRoutes = ProfileRoutes(
            verifier = verifier,
            membersProvider = { members.toList() },
            store = InMemoryProfileStore(),
            handles = HandleChanger { m, next -> m.copy(id = next) },
            accessControl = ac,
            addMemberHandler = { m, _ -> members += m; m },
        )
        application { routing { profileRoutes.install(this) } }

        // Adding a member with a robot's id or alias fails with 409 Conflict
        val robotDup = client.post("/api/members") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"alpha-claude","name":"Impostor","google":"imp@example.com"}""")
        }
        assertEquals(HttpStatusCode.Conflict, robotDup.status)
        assertContains(robotDup.bodyAsText(), "reserved_handle")

        val aliasDup = client.post("/api/members") {
            cookie("__session", "owner")
            contentType(ContentType.Application.Json)
            setBody("""{"id":"old-bot-alias","name":"Impostor 2","google":"imp2@example.com"}""")
        }
        assertEquals(HttpStatusCode.Conflict, aliasDup.status)

        // Changing handle to another person's id or a robot's id fails with 400
        val claimRobot = client.patch("/api/me") {
            cookie("__session", "contrib")
            contentType(ContentType.Application.Json)
            setBody("""{"handle":"alpha-claude"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, claimRobot.status)
        assertContains(claimRobot.bodyAsText(), "already taken")

        val claimPerson = client.patch("/api/me") {
            cookie("__session", "contrib")
            contentType(ContentType.Application.Json)
            setBody("""{"handle":"erin"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, claimPerson.status)
        assertContains(claimPerson.bodyAsText(), "already taken")
    }
}
