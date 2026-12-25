package space.ditto.server.core.git

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.encodeURLQueryComponent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import space.ditto.server.core.CoreJson
import space.ditto.server.core.SecurityValidators
import space.ditto.server.core.currentEpochMillis
import space.ditto.server.core.secureRandomBytes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * GitHub's "create an App from a manifest": our page posts the manifest to GitHub, the owner clicks Create, and GitHub
 * sends them back with a code that [exchange] turns into the App's id, key and webhook secret.
 */
internal class GitHubAppManifest(
    private val http: HttpClient?,
    private val apiBase: String,
    private val nowMillis: () -> Long = ::currentEpochMillis,
) {
    private val mutex = Mutex()
    private val states = linkedMapOf<String, Long>()

    /** A one-time value that ties GitHub's answer to a page we showed in the last ten minutes. */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun newState(): String {
        val now = nowMillis()
        val state = Base64.UrlSafe.encode(secureRandomBytes(24)).trimEnd('=')
        mutex.withLock {
            states.entries.removeAll { it.value <= now }
            while (states.size >= 32) {
                val oldest = states.keys.firstOrNull() ?: break
                states.remove(oldest)
            }
            states[state] = now + 10 * 60_000L
        }
        return state
    }

    suspend fun takeState(state: String): Boolean {
        val expires = mutex.withLock { states.remove(state) }
        return expires != null && nowMillis() <= expires
    }

    /** Null when GitHub refuses the code or does not answer. The result may still be incomplete. */
    suspend fun exchange(code: String): EventsAppCredentials? {
        val resp = runCatching {
            http?.post("${apiBase.trimEnd('/')}/app-manifests/${code.encodeURLPathPart()}/conversions") {
                header(HttpHeaders.Accept, "application/vnd.github+json")
                header(HttpHeaders.UserAgent, "dittoSPACE-kotlin-native")
            }
        }.getOrNull()
        if (resp == null || resp.status.value !in 200..299) return null
        val obj = runCatching { CoreJson.parseToJsonElement(resp.bodyAsText()).jsonObject }.getOrNull()
        return EventsAppCredentials(
            appId = obj?.get("id")?.jsonPrimitive?.longOrNull ?: 0L,
            slug = obj?.get("slug")?.jsonPrimitive?.contentOrNull.orEmpty().trim(),
            webhookSecret = obj?.get("webhook_secret")?.jsonPrimitive?.contentOrNull.orEmpty(),
            privateKeyPem = obj?.get("pem")?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }

    companion object {
        /** App names are unique across GitHub and at most 34 characters long, so ours end in the account they are for. */
        fun appName(prefix: String, dataRepo: String): String =
            listOf(prefix, dataRepo.substringBefore('/')).filter { it.isNotBlank() }.joinToString("-").take(34).trimEnd('-')

        /** GitHub hands [state] back next to the code. It refuses a manifest whose `redirect_url` has a query string. */
        fun formAction(newAppUrl: String, state: String): String = "$newAppUrl?state=${state.encodeURLQueryComponent()}"

        fun installUrl(slug: String): String? =
            SecurityValidators.safePathSegment(slug)?.let { "https://github.com/apps/${it.encodeURLPathPart()}/installations/new" }
    }
}

internal suspend fun ApplicationCall.respondGitHubPage(status: HttpStatusCode, title: String, innerHtml: String) {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header(
        "Content-Security-Policy",
        "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self' https://github.com",
    )
    val html = """
        <!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>dittoSPACE · ${escapeHtml(title)}</title>
        <style>
          body{margin:0;min-height:100vh;display:grid;place-items:center;background:#121318;color:#e4e2ea;font:15px/1.5 system-ui,-apple-system,sans-serif;padding:20px}
          .card{max-width:460px;width:100%;background:#1e1f26;border-radius:28px;padding:28px;box-sizing:border-box}
          .brand{font-size:16px;font-weight:500;margin-bottom:14px;color:#c7c5d0}.brand b{color:#c9bcff;font-weight:700}
          h1{margin:0 0 10px;font-size:21px;font-weight:600}.mut{color:#c7c5d0;margin:0 0 18px}.err{color:#ffb4ab;margin:0 0 18px}
          .actions{display:flex;gap:10px;align-items:center;flex-wrap:wrap}
          .btn{display:inline-flex;align-items:center;justify-content:center;height:40px;padding:0 20px;border-radius:20px;border:0;font:500 14px/1 system-ui,-apple-system,sans-serif;text-decoration:none;cursor:pointer}
          .btn.pri{background:#c9bcff;color:#2f2162}.btn.txt{background:transparent;color:#c9bcff}
          .mut a{color:#c9bcff}code{font-family:ui-monospace,monospace;font-size:13px}
        </style></head><body><main class="card"><div class="brand">ditto<b>SPACE</b></div><h1>${escapeHtml(title)}</h1>$innerHtml</main></body></html>
    """.trimIndent()
    respondText(html, ContentType.Text.Html, status)
}

internal fun escapeHtml(raw: String): String = buildString(raw.length) {
    for (c in raw) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }
}
