package space.ditto.server.core

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class ClientFirebaseConfig(
    val apiKey: String = "",
    val authDomain: String = "",
    val projectId: String = "",
)

@Serializable
data class ClientConfigPayload(
    val firebase: ClientFirebaseConfig = ClientFirebaseConfig(),
    val database: String = "",
    val providers: List<String> = emptyList(),
    val authDomains: List<String> = emptyList(),
    val project: String = "",
    val projectName: String = "",
    val local: Boolean = false,
    val privacy: Boolean = false,
    val openSignIn: Boolean = false,
    val mainUrl: String? = null,
    val oldHosts: List<String> = emptyList(),
    val backendOrigin: String? = null,
)

data class ClientConfig(
    val projectId: String = "",
    val apiKey: String = "",
    val authDomain: String = "",
    val database: String = "",
    val providers: List<String> = emptyList(),
    /** Addresses that sign people in themselves, not through [authDomain]. What passes them on to the server must serve `/__/auth/`. */
    val authDomains: List<String> = emptyList(),
    val board: String = "",
    val boardName: String = "",
    val local: Boolean = false,
    /** Whether the notice at `/privacy` names who runs this server. Until then the sign-in page has no link to it. */
    val privacy: Boolean = false,
    /** Whether anyone can sign in at the moment, so that the sign-in page can say so. */
    val openSignIn: () -> Boolean = { false },
    val mainAddress: MainAddress? = null,
) {
    fun toScriptBytes(): ByteArray {
        val payload = ClientConfigPayload(
            firebase = ClientFirebaseConfig(apiKey = apiKey, authDomain = authDomain, projectId = projectId),
            database = database,
            providers = providers,
            authDomains = authDomains,
            project = board,
            projectName = boardName,
            local = local,
            privacy = privacy,
            openSignIn = openSignIn(),
            mainUrl = mainAddress?.url,
            oldHosts = mainAddress?.oldHosts.orEmpty(),
            backendOrigin = mainAddress?.programs,
        )
        return ("window.DITTOSPACE_CONFIG = " + CoreJson.encodeToString(payload) + ";\n").encodeToByteArray()
    }
}

private val JsContentType = ContentType("text", "javascript").withParameter("charset", "utf-8")
private val STATIC_ENCODED_TRAVERSAL_RE = Regex("%(?:2e|2f|5c|00)", RegexOption.IGNORE_CASE)

internal fun sanitizeStaticRelativePath(rawPath: String): String? {
    if (rawPath.any { it.code < 0x20 || it.code == 0x7F }) return null
    if (rawPath.contains('\\') || rawPath.contains('\u0000') || rawPath.contains(':')) return null
    if (STATIC_ENCODED_TRAVERSAL_RE.containsMatchIn(rawPath)) return null
    if (rawPath.startsWith("//")) return null
    val clean = rawPath.trimStart('/')
    if (clean.isEmpty()) return "index.html"
    val parts = clean.split('/')
    if (parts.any { it.isEmpty() || it == "." || it == ".." || it.contains("..") }) return null
    return parts.joinToString("/")
}

internal fun guessContentType(path: String): ContentType = when {
    path.endsWith(".html", ignoreCase = true) -> ContentType.Text.Html.withParameter("charset", "utf-8")
    path.endsWith(".js", ignoreCase = true) -> JsContentType
    path.endsWith(".css", ignoreCase = true) -> ContentType.Text.CSS.withParameter("charset", "utf-8")
    path.endsWith(".json", ignoreCase = true) -> ContentType.Application.Json
    path.endsWith(".svg", ignoreCase = true) -> ContentType.Image.SVG
    path.endsWith(".png", ignoreCase = true) -> ContentType.Image.PNG
    path.endsWith(".jpg", ignoreCase = true) || path.endsWith(".jpeg", ignoreCase = true) -> ContentType.Image.JPEG
    path.endsWith(".webp", ignoreCase = true) -> ContentType("image", "webp")
    path.endsWith(".ico", ignoreCase = true) -> ContentType("image", "x-icon")
    path.endsWith(".woff2", ignoreCase = true) -> ContentType("font", "woff2")
    path.endsWith(".txt", ignoreCase = true) -> ContentType.Text.Plain
    else -> ContentType.Application.OctetStream
}

/** Sends a file of the website, or only "not changed" to a browser that has this version of it already. */
private suspend fun ApplicationCall.respondAsset(bytes: ByteArray, type: ContentType, gzip: Boolean = false) {
    // FNV-1a. It only tells versions of a file apart, so it needn't resist anybody.
    var hash = -3750763034362895579L
    for (b in bytes) hash = (hash xor (b.toLong() and 0xff)) * 1099511628211L
    val tag = "${bytes.size.toString(36)}-${hash.toULong().toString(36)}"
    response.header(HttpHeaders.ETag, "\"$tag\"")
    // A content network that packs the file again marks the tag as weak.
    if (request.headers[HttpHeaders.IfNoneMatch]?.split(',')?.any { it.trim().removePrefix("W/").trim('"') == tag } == true) {
        respondBytes(ByteArray(0), status = HttpStatusCode.NotModified)
    } else {
        if (gzip) response.header(HttpHeaders.ContentEncoding, "gzip")
        respondBytes(bytes, type, HttpStatusCode.OK)
    }
}

/**
 * Serves the static web bundle from [webDir], plus runtime `/config.js`,
 * pre-compressed `.js.gz` negotiation, and SPA fallback to `index.html`
 * without shadowing API or MCP routes.
 */
fun Routing.installStaticWeb(
    webDir: String,
    clientConfig: ClientConfig,
    readBytes: (String) -> ByteArray? = ::readFileBytes,
    exists: (String) -> Boolean = ::fileExists,
) {
    val root = webDir.trimEnd('/', '\\')

    get("/config.js") {
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytes(clientConfig.toScriptBytes(), JsContentType, HttpStatusCode.OK)
    }

    get("/{path...}") {
        // Inspect the raw undecoded request path first to reject %2e%2e, %2f, %5c, %00, \ and ..
        val rawRequestPath = call.request.uri.substringBefore('?')
        if (STATIC_ENCODED_TRAVERSAL_RE.containsMatchIn(rawRequestPath) ||
            rawRequestPath.contains("..") ||
            rawRequestPath.contains('\\') ||
            rawRequestPath.contains('\u0000') ||
            rawRequestPath.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            call.respondBytes(ByteArray(0), ContentType.Text.Plain, HttpStatusCode.BadRequest)
            return@get
        }
        val rawPath = call.parameters.getAll("path")?.joinToString("/") ?: ""
        if (rawPath == "api" || rawPath.startsWith("api/") || rawPath == "mcp" || rawPath.startsWith("mcp/")) {
            call.respondBytes(
                """{"error":"not_found"}""".encodeToByteArray(),
                ContentType.Application.Json,
                HttpStatusCode.NotFound,
            )
            return@get
        }
        val rel = sanitizeStaticRelativePath(rawPath)
        if (rel == null) {
            call.respondBytes(ByteArray(0), ContentType.Text.Plain, HttpStatusCode.BadRequest)
            return@get
        }

        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header(HttpHeaders.Vary, "Accept-Encoding")

        val acceptsGzip = call.request.headers[HttpHeaders.AcceptEncoding]
            ?.contains("gzip", ignoreCase = true) == true
        if (rel.endsWith(".js") && acceptsGzip) {
            val gzPath = "$root/$rel.gz"
            if (exists(gzPath)) {
                val gzBytes = readBytes(gzPath)
                if (gzBytes != null) {
                    call.respondAsset(gzBytes, JsContentType, gzip = true)
                    return@get
                }
            }
        }

        val filePath = "$root/$rel"
        val directBytes = if (exists(filePath)) readBytes(filePath) else null
        if (directBytes != null) {
            if (rel.endsWith(".svg", ignoreCase = true)) {
                call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
            }
            call.respondAsset(directBytes, guessContentType(rel))
            return@get
        }

        // SPA fallback for client-side routes (e.g. /chat/general, /roadmap, /wiki/home).
        if (!rel.contains('.')) {
            val indexBytes = readBytes("$root/index.html")
            if (indexBytes != null) {
                call.respondAsset(indexBytes, ContentType.Text.Html.withParameter("charset", "utf-8"))
                return@get
            }
        }

        call.respondBytes(ByteArray(0), ContentType.Text.Plain, HttpStatusCode.NotFound)
    }
}

/**
 * Serves static web assets from an in-memory provider [readAsset] (keyed by clean relative path
 * like `"index.html"`, `"app.js"`, `"app.css"`), used by the self-contained single-exe companion.
 */
fun Routing.installEmbeddedStaticWeb(
    clientConfig: ClientConfig,
    readAsset: (String) -> ByteArray?,
) {

    get("/config.js") {
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytes(clientConfig.toScriptBytes(), JsContentType, HttpStatusCode.OK)
    }

    get("/{path...}") {
        val rawRequestPath = call.request.uri.substringBefore('?')
        if (STATIC_ENCODED_TRAVERSAL_RE.containsMatchIn(rawRequestPath) ||
            rawRequestPath.contains("..") ||
            rawRequestPath.contains('\\') ||
            rawRequestPath.contains('\u0000') ||
            rawRequestPath.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            call.respondBytes(ByteArray(0), ContentType.Text.Plain, HttpStatusCode.BadRequest)
            return@get
        }
        val rawPath = call.parameters.getAll("path")?.joinToString("/") ?: ""
        if (rawPath == "api" || rawPath.startsWith("api/") || rawPath == "mcp" || rawPath.startsWith("mcp/")) {
            call.respondBytes(
                """{"error":"not_found"}""".encodeToByteArray(),
                ContentType.Application.Json,
                HttpStatusCode.NotFound,
            )
            return@get
        }
        val rel = sanitizeStaticRelativePath(rawPath)
        if (rel == null) {
            call.respondBytes(ByteArray(0), ContentType.Text.Plain, HttpStatusCode.BadRequest)
            return@get
        }

        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header(HttpHeaders.Vary, "Accept-Encoding")

        val acceptsGzip = call.request.headers[HttpHeaders.AcceptEncoding]
            ?.contains("gzip", ignoreCase = true) == true
        if (rel.endsWith(".js") && acceptsGzip) {
            val gzBytes = readAsset("$rel.gz")
            if (gzBytes != null) {
                call.respondAsset(gzBytes, JsContentType, gzip = true)
                return@get
            }
        }

        val directBytes = readAsset(rel)
        if (directBytes != null) {
            if (rel.endsWith(".svg", ignoreCase = true)) {
                call.response.header("Content-Security-Policy", "sandbox; default-src 'none'")
            }
            call.respondAsset(directBytes, guessContentType(rel))
            return@get
        }

        if (!rel.contains('.')) {
            val indexBytes = readAsset("index.html")
            if (indexBytes != null) {
                call.respondAsset(indexBytes, ContentType.Text.Html.withParameter("charset", "utf-8"))
                return@get
            }
        }

        call.respondBytes(ByteArray(0), ContentType.Text.Plain, HttpStatusCode.NotFound)
    }
}
