package space.ditto.server.core

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.request.uri
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import space.ditto.core.HealthDto

/**
 * Strips a leading [prefix] (default `"/space"`) from an incoming request URI while preserving
 * query parameters, returning `null` if the path does not match [prefix] as a whole path segment.
 */
internal fun stripBasePathPrefix(uri: String, prefix: String = "/space"): String? {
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
 * rewrites on `https://team.example/space`).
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
    fun install(routing: Routing)
}

data class CoreServerConfig(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val version: String = "kotlin-native-dev",
    val webDir: String? = null,
    val clientConfig: ClientConfig = ClientConfig(),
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
    if (pluginOrNull(StripBasePathPlugin) == null) {
        install(StripBasePathPlugin)
    }
    val pluginNames = plugins.map { it.name }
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
        runtime?.installCoreRoutes(this)
        plugins.forEach { plugin ->
            plugin.install(this)
        }
        val webDir = config.webDir
        if (!webDir.isNullOrBlank()) {
            installStaticWeb(webDir, config.clientConfig)
        }
    }
}
