package space.ditto.server.core

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes

/** Where the website can be served besides the top of a domain. */
const val APP_BASE = "/space"

/**
 * The address people use, when an installation has more than one (`DS_MAIN_URL`). Pages that somebody opens at another
 * address send them there, and links that the server writes for people start with it. Programs (MCP and its sign-in, the
 * companion, webhooks) stay at [programs]: many drop a redirected POST, or their sign-in with it.
 */
class MainAddress private constructor(
    /** `https://example.com` or `https://example.com/space`, without a slash at the end. */
    val url: String,
    /** `DS_PUBLIC_URL`, the address that programs were set up with. */
    val programs: String,
) {
    /** The hosts whose pages lead to [url]. Only hosts known to be old: sending everything else on could go in circles. */
    val oldHosts: List<String> = listOf(hostOf(programs)).filter { it != hostOf(url) }

    companion object {
        private val FORM = Regex("^https://[a-z0-9-]+(\\.[a-z0-9-]+)+($APP_BASE)?$")

        private fun hostOf(url: String) = url.substringAfter("://").substringBefore('/').lowercase()

        /** Null when there is just one address. */
        fun of(mainUrl: String, publicUrl: String): MainAddress? {
            val main = mainUrl.trim().trimEnd('/')
            val programs = publicUrl.trim().trimEnd('/')
            if (main.isEmpty() || main == programs) return null
            require(FORM.matches(main)) { "DS_MAIN_URL must look like https://example.com or https://example.com$APP_BASE" }
            require(programs.isNotEmpty()) { "DS_MAIN_URL also needs DS_PUBLIC_URL, the address that programs use" }
            return MainAddress(main, programs)
        }
    }
}

/** What comes before the app's own paths in the address this request was made to: empty, or [APP_BASE]. */
val ApplicationCall.appBase: String
    get() = if (stripBasePathPrefix(request.local.uri) != null) APP_BASE else ""

private val PROGRAM_PATHS = Regex("^/(mcp|companion|events|\\.well-known)(?=[/?]|$)")

/**
 * Sends a browser that opens a page at an old address to the same page at the main one. Browsers ask for a page with
 * `Accept: text/html`; pictures inside pages, scripts and programs don't, and get their answer here as before.
 */
internal fun toMainAddress(main: MainAddress) = createApplicationPlugin(name = "ToMainAddress") {
    onCall { call ->
        val request = call.request
        // Behind a content network, Host is the server's own name.
        val host = (request.headers["X-Forwarded-Host"] ?: request.headers[HttpHeaders.Host]).orEmpty().substringBefore(',').trim().lowercase()
        if (host !in main.oldHosts || request.httpMethod != HttpMethod.Get || PROGRAM_PATHS.containsMatchIn(request.uri)) return@onCall
        if (request.headers[HttpHeaders.Accept]?.contains("text/html", ignoreCase = true) != true) return@onCall
        // Not a permanent redirect: browsers would remember it after the setting is changed back.
        call.response.header(HttpHeaders.Location, main.url + request.uri)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header(HttpHeaders.Vary, "Accept, X-Forwarded-Host")
        call.respondBytes(ByteArray(0), status = HttpStatusCode.Found)
    }
}
