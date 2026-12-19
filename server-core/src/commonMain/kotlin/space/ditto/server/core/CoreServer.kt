package space.ditto.server.core

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import space.ditto.core.HealthDto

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
