package space.ditto.server.core.local

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.routing.Routing
import io.ktor.server.routing.post
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.auth.respondJson
import space.ditto.server.core.receiveBoundedText

/** Most entries one `activity_push` call may carry. */
const val MAX_ACTIVITY_PUSH_ENTRIES = 1000

/**
 * The companion's only open call: `POST /mcp` on `127.0.0.1`, an MCP endpoint with one tool, `activity_push`.
 * It needs no sign-in, because it can only add or replace activity entries. It never returns stored entries.
 * Browser pages are refused: they send an `Origin` header, and no CORS header is ever returned.
 */
class LocalActivityPushRoutes(private val store: LocalActivityStore) {
    fun install(routing: Routing) {
        routing.post("/mcp") {
            when {
                call.request.headers[HttpHeaders.Origin] != null ->
                    call.respondJson(HttpStatusCode.Forbidden, """{"error":"browser_not_allowed"}""")
                !call.request.contentType().match(ContentType.Application.Json) ->
                    call.respondJson(HttpStatusCode.UnsupportedMediaType, """{"error":"json_required"}""")
                else -> handle(call)
            }
        }
    }

    private suspend fun handle(call: ApplicationCall) {
        val raw = call.receiveBoundedText(4 * 1024 * 1024)
        if (raw == null) {
            call.respondJson(HttpStatusCode.PayloadTooLarge, """{"error":"too_large"}""")
            return
        }
        val response = handleJsonRpc(raw)
        if (response == null) {
            call.respondJson(HttpStatusCode.Accepted, "{}")
        } else {
            call.respondJson(HttpStatusCode.OK, CoreJson.encodeToString(response))
        }
    }

    private suspend fun handleJsonRpc(rawBody: String): JsonObject? {
        val req = runCatching { CoreJson.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            ?: return rpcError(null, -32700, "Parse error")
        val id = req["id"]
        val method = (req["method"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val params = req["params"] as? JsonObject ?: JsonObject(emptyMap())
        if (method.startsWith("notifications/")) return null

        return when (method) {
            "initialize" -> rpcResult(
                id,
                buildJsonObject {
                    put("protocolVersion", "2025-03-26")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                    put("serverInfo", buildJsonObject {
                        put("name", "dittospace-activitywatch")
                        put("version", "0.3.0")
                    })
                },
            )
            "ping" -> rpcResult(id, buildJsonObject {})
            "tools/list" -> rpcResult(id, buildJsonObject { put("tools", buildJsonArray { add(pushToolSchema()) }) })
            "tools/call" -> {
                val name = (params["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (name == PUSH_TOOL) {
                    push(id, params["arguments"] as? JsonObject ?: JsonObject(emptyMap()))
                } else {
                    rpcError(id, -32602, "Unknown tool: $name")
                }
            }
            else -> rpcError(id, -32601, "Method not found: $method")
        }
    }

    private suspend fun push(id: JsonElement?, args: JsonObject): JsonObject = try {
        val entries = decodeEntries(args)
        val total = store.upsert(entries)
        toolResult(id, isError = false, buildJsonObject {
            put("saved", entries.size)
            put("total_entries", total)
        })
    } catch (e: LocalActivityException) {
        toolResult(id, isError = true, buildJsonObject { put("error", e.message) })
    }

    private fun decodeEntries(args: JsonObject): List<LocalActivityEntry> {
        val array = args["entries"] as? JsonArray ?: throw LocalActivityException("entries is missing")
        if (array.size !in 1..MAX_ACTIVITY_PUSH_ENTRIES) {
            throw LocalActivityException("entries must hold 1 to $MAX_ACTIVITY_PUSH_ENTRIES items")
        }
        return array.mapIndexed { index, element ->
            try {
                strictJson.decodeFromJsonElement<LocalActivityEntry>(element)
            } catch (e: IllegalArgumentException) {
                throw LocalActivityException("entries[$index]: ${e.message?.lineSequence()?.first()}")
            }
        }
    }

    private fun toolResult(id: JsonElement?, isError: Boolean, body: JsonObject): JsonObject = rpcResult(
        id,
        buildJsonObject {
            put("isError", isError)
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", CoreJson.encodeToString(body))
                })
            })
        },
    )

    private fun pushToolSchema(): JsonObject = buildJsonObject {
        fun text(max: Int, description: String) = buildJsonObject {
            put("type", "string")
            put("maxLength", max)
            put("description", description)
        }
        put("name", PUSH_TOOL)
        put(
            "description",
            "Save time entries derived from ActivityWatch to a private markdown file on this PC. " +
                "Pushing an existing id replaces that entry. If any entry is invalid, nothing is saved.",
        )
        put("inputSchema", buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", buildJsonArray { add("entries") })
            put("properties", buildJsonObject {
                put("entries", buildJsonObject {
                    put("type", "array")
                    put("minItems", 1)
                    put("maxItems", MAX_ACTIVITY_PUSH_ENTRIES)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("additionalProperties", false)
                        put("required", buildJsonArray { add("id"); add("date"); add("duration_seconds") })
                        put("properties", buildJsonObject {
                            put("id", text(120, "Stable ID, so that a repeated push replaces the entry"))
                            put("date", buildJsonObject {
                                put("type", "string")
                                put("format", "date")
                                put("description", "The user's local calendar date, YYYY-MM-DD. Split entries at midnight")
                            })
                            put("duration_seconds", buildJsonObject {
                                put("type", "integer")
                                put("minimum", 1)
                                put("maximum", MAX_ENTRY_SECONDS)
                            })
                            put("project", text(96, "dittoSPACE project ID or a custom project name"))
                            put("task_id", text(48, "dittoSPACE task ID, such as CAD-42"))
                            put("task_name", text(120, "Custom activity name, used when there is no task_id"))
                            put("start", text(48, "ISO-8601 time"))
                            put("end", text(48, "ISO-8601 time, after start"))
                            put("source", text(48, "Where the entry came from. Default: activitywatch"))
                            put("notes", text(240, "Short free text"))
                        })
                    })
                })
            })
        })
    }

    private fun rpcResult(id: JsonElement?, result: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        put("result", result)
    }

    private fun rpcError(id: JsonElement?, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    private companion object {
        const val PUSH_TOOL = "activity_push"
        val strictJson = Json { ignoreUnknownKeys = false }
    }
}
