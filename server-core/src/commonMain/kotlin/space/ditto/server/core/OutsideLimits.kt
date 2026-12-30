package space.ditto.server.core

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.auth.AccessControl
import space.ditto.server.core.auth.MemberPrincipal
import space.ditto.server.core.auth.SessionVerifier
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.gcp.FirestoreClient

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR
private const val MB = 1024L * 1024L
private const val EVERYONE = "everyone"

/** Somebody from outside reached a limit. The call ends with 429 and this [message]. */
class OutsideRefusal(val waitMillis: Long, override val message: String, val code: String = "rate_limited") : RuntimeException(message)

suspend fun ApplicationCall.respondOutsideRefusal(e: OutsideRefusal) {
    response.header(HttpHeaders.RetryAfter, ((e.waitMillis + 999L) / 1000L).coerceAtLeast(1L).toString())
    respondJson(
        HttpStatusCode.TooManyRequests,
        buildJsonObject { put("error", e.code); put("message", e.message) }.toString(),
    )
}

/** What people from outside can do at most: one of them, and all of them together. */
data class OutsideNumbers(
    val requestsPerMinute: Int = 240,
    val requestsPerHour: Int = 1_500,
    val requestsPerHourTogether: Int = 6_000,
    /** A look at a wiki page's history makes the server ask GitHub several times, which allows it 5,000 requests an hour. */
    val historiesPerHour: Int = 30,
    val historiesPerHourTogether: Int = 200,
    /** New accounts of people who sign in without having been added, by network address. */
    val joinsPerHour: Int = 5,
    val joinsPerDayTogether: Int = 100,
    /** People from outside with an account. The server reads and keeps everybody's, so this bounds what they cost for good. */
    val peopleTogether: Int = 500,
    val itemsPerHour: Int = 10,
    val itemsPerDay: Int = 20,
    val itemsPerDayTogether: Int = 200,
    val picturesPerHour: Int = 10,
    val picturesPerDay: Int = 20,
    val pictureBytesPerDay: Long = 20 * MB,
    val reportBytesPerDay: Long = 100 * MB,
    /** Kept pictures and files. The one number that holds over a restart, since what is kept costs money until it is deleted. */
    val storedBytesPerDayTogether: Long = 1024 * MB,
    val downloadBytesPerDay: Long = 500 * MB,
    val downloadBytesPerDayTogether: Long = 2048 * MB,
    /** Files of reports that nobody has sent yet. They are deleted after an hour. */
    val stagedBytesPerHourTogether: Long = 1024 * MB,
)

/** Remembers how many bytes came from outside on a day, so that a restart does not start the day again. */
interface OutsideUsage {
    suspend fun read(): Pair<String, Long>?
    suspend fun write(day: String, bytes: Long)
}

class InMemoryOutsideUsage : OutsideUsage {
    private val lock = Mutex()
    private var kept: Pair<String, Long>? = null
    override suspend fun read(): Pair<String, Long>? = lock.withLock { kept }
    override suspend fun write(day: String, bytes: Long) = lock.withLock { kept = day to bytes }
}

/** One small document without anybody's name in it: a read after a start, and a write for each upload from outside. */
class FirestoreOutsideUsage(private val fs: FirestoreClient) : OutsideUsage {
    override suspend fun read(): Pair<String, Long>? {
        val f = fs.getDocument("sys/outside_usage")?.fields ?: return null
        val day = (f["day"] as? JsonPrimitive)?.contentOrNull ?: return null
        return day to ((f["bytes"] as? JsonPrimitive)?.longOrNull ?: 0L)
    }

    override suspend fun write(day: String, bytes: Long) {
        fs.patchDocument("sys/outside_usage", buildJsonObject { put("day", day); put("bytes", bytes) })
    }
}

/**
 * Bounds what people from outside can cost: everybody whose items need approval, signed in or not (DS-108).
 * Nobody the workspace trusts is ever counted here. All functions throw [OutsideRefusal] when a limit is reached.
 */
class OutsideLimits(
    private val numbers: OutsideNumbers = OutsideNumbers(),
    private val usage: OutsideUsage = InMemoryOutsideUsage(),
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private fun limiter(window: Long, count: Int, bytes: Long = Long.MAX_VALUE) = ActorRateLimiter(window, count, bytes, nowMillis)

    private val minuteRequests = limiter(60_000L, numbers.requestsPerMinute)
    private val hourRequests = limiter(HOUR, numbers.requestsPerHour)
    private val allRequests = limiter(HOUR, numbers.requestsPerHourTogether)
    private val histories = limiter(HOUR, numbers.historiesPerHour)
    private val allHistories = limiter(HOUR, numbers.historiesPerHourTogether)
    private val joins = limiter(HOUR, numbers.joinsPerHour)
    private val allJoins = limiter(DAY, numbers.joinsPerDayTogether)
    private val hourItems = limiter(HOUR, numbers.itemsPerHour)
    private val dayItems = limiter(DAY, numbers.itemsPerDay)
    private val hourPictures = limiter(HOUR, numbers.picturesPerHour)
    private val dayPictures = limiter(DAY, numbers.picturesPerDay, numbers.pictureBytesPerDay)
    private val dayReportBytes = limiter(DAY, 1_000, numbers.reportBytesPerDay)
    private val downloads = limiter(DAY, 10_000, numbers.downloadBytesPerDay)
    private val allDownloads = limiter(DAY, 50_000, numbers.downloadBytesPerDayTogether)
    private val allStaged = limiter(HOUR, 3_000, numbers.stagedBytesPerHourTogether)

    private val storedLock = Mutex()
    private var stored: Pair<String, Long>? = null

    private suspend fun ActorRateLimiter.take(who: String, message: String, bytes: Long = 0L) {
        val wait = tryAcquire(who, bytes)
        if (wait > 0L) throw OutsideRefusal(wait, message)
    }

    suspend fun request(who: String) {
        val message = "Too many requests. Please wait a moment and try again."
        minuteRequests.take(who, message)
        hourRequests.take(who, message)
        allRequests.take(EVERYONE, "The site is very busy. Please try again later.")
    }

    suspend fun history(who: String) {
        val message = "You looked at many page histories recently. Please try again later."
        histories.take(who, message)
        allHistories.take(EVERYONE, message)
    }

    /** Somebody at [address] signs in without having been added, while [people] from outside have an account. */
    suspend fun join(address: String, people: Int) {
        val wait = if (people >= numbers.peopleTogether) DAY else joins.tryAcquire(address).takeIf { it > 0L } ?: allJoins.tryAcquire(EVERYONE)
        if (wait > 0L) throw OutsideRefusal(wait, "No new accounts right now. Please try again later.", "no_new_accounts")
    }

    /**
     * [who] sends in an item. Waiting items count from [backlog] too, so the limits for a day hold over a restart.
     * [author] is who the item will be from: people who are not signed in share one.
     */
    suspend fun item(who: String, author: String?, backlog: BacklogService) {
        val message = "Too many items created recently. Please try again later."
        val since = formatEpochMillisIso(nowMillis() - DAY).take(19)
        val recent = backlog.unapprovedItems().filter { it.createdAt.take(19) > since }
        if (recent.size >= numbers.itemsPerDayTogether || (author != null && recent.count { it.createdBy.equals(author, ignoreCase = true) } >= numbers.itemsPerDay)) {
            throw OutsideRefusal(HOUR, message)
        }
        hourItems.take(who, message)
        dayItems.take(who, message)
    }

    suspend fun picture(who: String, bytes: Long) {
        val message = "Upload limit reached. Please try again later."
        hourPictures.take(who, message)
        dayPictures.take(who, message, bytes)
        store(bytes, message)
    }

    /** The files of a report that is being sent. */
    suspend fun reportFiles(who: String, bytes: Long) {
        if (bytes == 0L) return
        val message = "Too many files sent recently. Remove the files, or try again later."
        dayReportBytes.take(who, message, bytes)
        store(bytes, message)
    }

    private suspend fun store(bytes: Long, message: String) = storedLock.withLock {
        val now = nowMillis()
        val today = formatEpochMillisIso(now).take(10)
        val before = (stored ?: usage.read())?.takeIf { it.first == today }?.second ?: 0L
        if (before + bytes > numbers.storedBytesPerDayTogether) {
            println("outside limits: ${before / MB} MB of files came from outside today, more is refused until midnight UTC")
            throw OutsideRefusal(DAY - now % DAY, message)
        }
        usage.write(today, before + bytes)
        stored = today to (before + bytes)
    }

    /** Files of a report before it is sent. An app hands them in for trusted people too, so only the sum is limited. */
    suspend fun staged(bytes: Long) = allStaged.take(EVERYONE, "Too many files were sent recently. Please try again later.", bytes)

    suspend fun download(who: String, bytes: Long) {
        val message = "Too much was downloaded recently. Please try again later."
        downloads.take(who, message, bytes)
        allDownloads.take(EVERYONE, message, bytes)
    }
}

/** Counts each request of a signed-in person from outside, wherever a route asks who is calling. */
class OutsideLimitedVerifier(
    private val inner: SessionVerifier,
    private val limits: OutsideLimits,
    private val accessControl: AccessControl,
) : SessionVerifier {
    override suspend fun verify(cookieValue: String): MemberPrincipal? {
        val p = inner.verify(cookieValue) ?: return null
        if (!accessControl.isTrusted(p.member.id, p.member.role)) limits.request(p.member.id)
        return p
    }
}
