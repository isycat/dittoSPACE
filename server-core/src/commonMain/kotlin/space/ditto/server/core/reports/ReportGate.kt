package space.ditto.server.core.reports

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lets one report through per [gapMillis] for each person or address. */
internal class ReportGate(private val gapMillis: Long, private val nowMillis: () -> Long) {
    private val last = linkedMapOf<String, Long>()
    private val lock = Mutex()

    /** Null when [who] may send now, which counts as a report. Otherwise how many milliseconds are left. */
    suspend fun enter(who: String): Long? = lock.withLock {
        val now = nowMillis()
        last.entries.removeAll { now - it.value >= gapMillis }
        last[who]?.let { return@withLock gapMillis - (now - it) }
        if (gapMillis > 0) last[who] = now
        null
    }

    /** The report of [who] was refused for another reason, so it doesn't count. */
    suspend fun leave(who: String) { lock.withLock { last.remove(who) } }
}

/**
 * The address a call comes from. Behind a content network the connection itself is the network's, so its own header
 * goes first. Without one it is the address that the server's front end saw, which it adds last.
 */
internal fun clientAddress(call: ApplicationCall): String =
    call.request.headers["Fastly-Client-IP"]?.trim()?.ifEmpty { null }
        ?: call.request.headers["X-Forwarded-For"]?.substringAfterLast(',')?.trim()?.ifEmpty { null }
        ?: call.request.origin.remoteHost
