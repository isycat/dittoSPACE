package space.ditto.server.ai

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson

/**
 * RFC 9728 (OAuth Protected Resource Metadata) and RFC 8414 (Authorization
 * Server Metadata) endpoints for MCP clients. Isolated strictly in :server-ai.
 */
class OAuthMetadataRoutes(
    private val publicOrigin: String = "https://dittospace.example.com",
) {
    private val origin = publicOrigin.trimEnd('/')

    fun install(routing: Routing) {
        val prmJson = CoreJson.encodeToString(
            buildJsonObject {
                put("resource", "$origin/mcp")
                put("authorization_servers", buildJsonArray { add(JsonPrimitive(origin)) })
                put("bearer_methods_supported", buildJsonArray { add(JsonPrimitive("header")) })
            },
        )
        val asJson = CoreJson.encodeToString(
            buildJsonObject {
                put("issuer", origin)
                put("authorization_endpoint", "$origin/oauth/authorize")
                put("token_endpoint", "$origin/oauth/token")
                put("registration_endpoint", "$origin/oauth/register")
                put("revocation_endpoint", "$origin/oauth/revoke")
                put("response_types_supported", buildJsonArray { add(JsonPrimitive("code")) })
                put("grant_types_supported", buildJsonArray {
                    add(JsonPrimitive("authorization_code"))
                    add(JsonPrimitive("refresh_token"))
                })
                put("code_challenge_methods_supported", buildJsonArray { add(JsonPrimitive("S256")) })
            },
        )

        routing.get("/.well-known/oauth-protected-resource") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(prmJson, ContentType.Application.Json, HttpStatusCode.OK)
        }
        routing.get("/.well-known/oauth-protected-resource/mcp") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(prmJson, ContentType.Application.Json, HttpStatusCode.OK)
        }
        routing.get("/.well-known/oauth-protected-resource/mcp/{rt}") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(prmJson, ContentType.Application.Json, HttpStatusCode.OK)
        }
        routing.get("/.well-known/oauth-authorization-server") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(asJson, ContentType.Application.Json, HttpStatusCode.OK)
        }
    }
}
