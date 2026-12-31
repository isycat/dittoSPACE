package space.ditto.server.core

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import space.ditto.core.HealthDto
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Exact SHA-256 hash of the single-line static boot script in `web/src/jsMain/resources/index.html`. */
const val BOOT_SCRIPT_CSP_HASH = "'sha256-H9U273QfjKN0HNapUiIkkdfqab8iFRtLLshDipkiY8Q='"

const val HTML_CONTENT_SECURITY_POLICY =
    "default-src 'self'; " +
        "script-src 'self' $BOOT_SCRIPT_CSP_HASH https://apis.google.com; " +
        "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; " +
        "font-src 'self' data: https://fonts.gstatic.com; " +
        "img-src 'self' https: data: blob:; " +
        "connect-src 'self' https://*.googleapis.com https://*.firebaseio.com wss://*.firebaseio.com https://securetoken.googleapis.com https://identitytoolkit.googleapis.com https://firestore.googleapis.com; " +
        "frame-src 'self' https://*.firebaseapp.com https://*.web.app https://accounts.google.com; " +
        "object-src 'none'; " +
        "base-uri 'none'; " +
        "frame-ancestors 'none'; " +
        "form-action 'self'"

const val API_CONTENT_SECURITY_POLICY = "default-src 'none'; frame-ancestors 'none'"

/**
 * Attaches strict security headers (`X-Content-Type-Options`, `X-Frame-Options`,
 * `Referrer-Policy`, `Permissions-Policy`, and `Content-Security-Policy`) on every
 * HTTP response without overriding stricter per-route headers (e.g. image sandbox CSP).
 */
val SecurityHeadersPlugin = createApplicationPlugin(name = "SecurityHeaders") {
    onCallRespond { call, body ->
        if (call.response.headers["X-Content-Type-Options"] == null) {
            call.response.header("X-Content-Type-Options", "nosniff")
        }
        if (call.response.headers["X-Frame-Options"] == null) {
            call.response.header("X-Frame-Options", "DENY")
        }
        if (call.response.headers["Referrer-Policy"] == null) {
            call.response.header("Referrer-Policy", "strict-origin-when-cross-origin")
        }
        if (call.response.headers["Permissions-Policy"] == null) {
            call.response.header("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()")
        }
        if (call.response.headers["Strict-Transport-Security"] == null &&
            SecurityValidators.safeForwardedProto(call.request.headers["X-Forwarded-Proto"]) == "https"
        ) {
            call.response.header("Strict-Transport-Security", "max-age=31536000; includeSubDomains")
        }
        if (call.response.headers["Content-Security-Policy"] == null) {
            val ct = (body as? OutgoingContent)?.contentType
            val isHtml = ct?.match(ContentType.Text.Html) == true
            call.response.header(
                "Content-Security-Policy",
                if (isHtml) HTML_CONTENT_SECURITY_POLICY else API_CONTENT_SECURITY_POLICY,
            )
        }
    }
}

/** What search engines read on every response unless the deployment sets `DS_SEARCH_ENGINES=true`. */
const val ROBOTS_TAG = "noindex, nofollow, noarchive"

/** Keeps every page, file and API answer out of search results. */
val HideFromSearchPlugin = createApplicationPlugin(name = "HideFromSearch") {
    onCallRespond { call, _ -> call.response.header("X-Robots-Tag", ROBOTS_TAG) }
}

private const val ROBOTS_ALLOW_ALL = "User-agent: *\nDisallow:\n"
private const val ROBOTS_DENY_ALL = "User-agent: *\nDisallow: /\n"

/**
 * `/robots.txt`. The one in the web bundle keeps crawlers away but lets search engines in far enough to read
 * [ROBOTS_TAG]. Without a web bundle there are no pages to list, so everything is refused.
 */
private fun Routing.installRobotsTxt(config: CoreServerConfig) {
    val text = if (config.searchEngines) {
        ROBOTS_ALLOW_ALL
    } else {
        val bundled = config.webDir?.takeIf { it.isNotBlank() }?.let { readFileBytes(it.trimEnd('/', '\\') + "/robots.txt") }
            ?: config.embeddedWebReader?.invoke("robots.txt")
        bundled?.decodeToString() ?: ROBOTS_DENY_ALL
    }
    get("/robots.txt") { call.respondText(text, ContentType.Text.Plain) }
}

/**
 * Strips a leading [prefix] (default `"/space"`) from an incoming request URI while preserving
 * query parameters, returning `null` if the path does not match [prefix] as a whole path segment.
 */
internal fun stripBasePathPrefix(uri: String, prefix: String = APP_BASE): String? {
    val q = uri.indexOf('?')
    val path = if (q >= 0) uri.substring(0, q) else uri
    val query = if (q >= 0) uri.substring(q) else ""
    val stripped = when {
        path == prefix -> "/"
        path.startsWith("$prefix/") -> path.removePrefix(prefix)
        else -> return null
    }
    return stripped + query
}

/**
 * Transparently strips a leading `/space` prefix from incoming request paths before routing
 * so the same Cloud Run service can be served at both `/` and `/space` (e.g. via Firebase Hosting
 * rewrites on `https://example.com/space`).
 */
val StripBasePathPlugin = createApplicationPlugin(name = "StripBasePath") {
    application.intercept(ApplicationCallPipeline.Setup) {
        val rewritten = stripBasePathPrefix(call.request.uri)
        if (rewritten != null) {
            call.mutableOriginConnectionPoint.uri = rewritten
        }
    }
}

/**
 * Extension point for optional add-on modules (such as :server-ai).
 * :server-core never imports any AI/coordinator/MCP types; add-ons attach via
 * this interface at startup.
 */
interface ServerPlugin {
    val name: String
    val reportedNames: List<String> get() = listOf(name)
    fun install(routing: Routing)

    /** Called when the server stops: completes work that goes on after its request got an answer, as fast as possible. */
    suspend fun finish() {}
}

/**
 * Strict loopback guard for local companion servers: rejects any request whose Host header
 * is not `127.0.0.1`, `localhost`, or `[::1]` (with optional port) to prevent DNS rebinding
 * or accidental exposure outside localhost.
 */
internal fun isLoopbackHostHeader(rawHost: String?): Boolean {
    val host = rawHost?.trim()?.lowercase() ?: return false
    if (host.isEmpty()) return false
    val bare = if (host.startsWith('[')) {
        val end = host.indexOf(']')
        if (end < 0) return false
        host.substring(0, end + 1)
    } else {
        host.substringBefore(':')
    }
    return bare == "127.0.0.1" || bare == "localhost" || bare == "[::1]"
}

val LocalhostOnlyPlugin = createApplicationPlugin(name = "LocalhostOnly") {
    onCall { call ->
        val hostHeader = call.request.headers["Host"]
        if (!isLoopbackHostHeader(hostHeader)) {
            call.respondText("localhost only\n", ContentType.Text.Plain, HttpStatusCode.Forbidden)
        }
    }
}

/**
 * Ends a request before Cloud Run's own 61 s limit does, with an answer instead of a dropped connection.
 * It stops anything that waits; it cannot stop code that never waits.
 */
private val REQUEST_LIMIT = 30.seconds
private val LONG_REQUEST_LIMIT = 50.seconds
private val LONG_REQUEST_PATHS = listOf("/api/github/resync", "/api/images", "/api/reports", "/api/files/", "/companion/update/files/")
private val CHAT_IMAGES_PATH = Regex("^/api/chat/channels/[^/?]+/images")

internal fun requestLimit(uri: String): Duration =
    if (LONG_REQUEST_PATHS.any(uri::startsWith) || CHAT_IMAGES_PATH.containsMatchIn(uri)) LONG_REQUEST_LIMIT else REQUEST_LIMIT

private fun Application.installRequestLimit(limit: (String) -> Duration) {
    intercept(ApplicationCallPipeline.Plugins) {
        val started = TimeSource.Monotonic.markNow()
        val finished = try {
            withTimeoutOrNull(limit(call.request.uri)) { proceed() }
        } catch (e: OutsideRefusal) {
            if (call.response.isCommitted) throw e
            call.respondOutsideRefusal(e)
        }
        if (finished == null) {
            println(formatTiming("request", "${call.request.httpMethod.value} ${call.request.path()}", started.elapsedNow(), "timed out"))
            if (!call.response.isCommitted) {
                call.respondText(
                    """{"error":"timeout","message":"the server took too long; try again"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.ServiceUnavailable,
                )
            }
        }
    }
}

data class CoreServerConfig(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val version: String = "kotlin-native-dev",
    val webDir: String? = null,
    val clientConfig: ClientConfig = ClientConfig(),
    val localhostOnly: Boolean = false,
    /** False hides this installation from search engines and other crawlers. */
    val searchEngines: Boolean = false,
    /** Null when this installation has one address. */
    val mainAddress: MainAddress? = null,
    /** Null when nobody named any, see [clientAddress]. */
    val trustedProxies: TrustedProxies? = null,
    val embeddedWebReader: ((String) -> ByteArray?)? = null,
    val requestLimit: (String) -> Duration = ::requestLimit,
)

val CoreJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

fun Application.configureCoreServer(
    config: CoreServerConfig = CoreServerConfig(),
    plugins: List<ServerPlugin> = emptyList(),
    runtime: CoreRuntime? = null,
) {
    if (config.localhostOnly && pluginOrNull(LocalhostOnlyPlugin) == null) {
        install(LocalhostOnlyPlugin)
    }
    if (pluginOrNull(StripBasePathPlugin) == null) {
        install(StripBasePathPlugin)
    }
    if (pluginOrNull(SecurityHeadersPlugin) == null) {
        install(SecurityHeadersPlugin)
    }
    if (!config.searchEngines && pluginOrNull(HideFromSearchPlugin) == null) {
        install(HideFromSearchPlugin)
    }
    config.trustedProxies?.let { attributes.put(TrustedProxiesKey, it) }
    config.mainAddress?.let { install(toMainAddress(it)) }
    installRequestLimit(config.requestLimit)
    val pluginNames = plugins.flatMap { it.reportedNames }
    routing {
        // Matches Go backend GET /health ("ok\n") for Cloud Run health probes.
        get("/health") {
            call.respondText("ok\n", ContentType.Text.Plain, HttpStatusCode.OK)
        }
        get("/api/health") {
            val payload = CoreJson.encodeToString(
                HealthDto(
                    status = "ok",
                    engine = "kotlin-native",
                    version = config.version,
                    plugins = pluginNames,
                ),
            )
            call.respondText(payload, ContentType.Application.Json, HttpStatusCode.OK)
        }
        installRobotsTxt(config)
        runtime?.installCoreRoutes(this)
        plugins.forEach { plugin ->
            plugin.install(this)
        }
        val embeddedWeb = config.embeddedWebReader
        val webDir = config.webDir
        when {
            !webDir.isNullOrBlank() -> installStaticWeb(webDir, config.clientConfig)
            embeddedWeb != null -> installEmbeddedStaticWeb(config.clientConfig, embeddedWeb)
        }
    }
}
