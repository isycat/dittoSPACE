package space.ditto.server.ai

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import space.ditto.server.core.CoreJson
import space.ditto.server.core.backlog.BacklogService
import space.ditto.server.core.chat.ChatExtensions
import space.ditto.server.core.chat.ChatService

private const val MCP_CHAT_BUDGET_BYTES = 10_000
private const val MCP_CHAT_DEFAULT_LIMIT = 10
private const val MCP_CHAT_MAX_LIMIT = 20

@Serializable
private data class JsonRpcRequest(
    val jsonrpc: String = "2.0",
    val id: JsonElement = JsonNull,
    val method: String = "",
    val params: JsonObject = JsonObject(emptyMap()),
)

fun interface McpAuthenticator {
    suspend fun authenticate(bearerToken: String): String? // returns coordinatorId
}

/**
 * Isolated Streamable HTTP MCP JSON-RPC 2.0 server in :server-ai.
 * Preserves all token-budget caps (chat_read default 10 / max 20 / ~10 KB cap,
 * single-seq lookup, unread_only + auto-advancing last_read_seq, lawbook injection).
 */
class McpHandler(
    private val auth: McpAuthenticator,
    private val coordinators: CoordinatorRegistry,
    private val lawbook: LawbookService,
    private val chat: ChatService?,
    private val chatExtensions: ChatExtensions? = null,
    private val backlog: BacklogService?,
    private val publicOrigin: String = "",
) {
    fun install(routing: Routing) {
        routing.post("/mcp") { handle(call) }
        routing.post("/mcp/{rt}") { handle(call) }
    }

    private suspend fun handle(call: ApplicationCall) {
        val authHeader = call.request.headers[HttpHeaders.Authorization].orEmpty()
        val token = authHeader.removePrefix("Bearer ").trim()
        val coordinatorId = if (authHeader.startsWith("Bearer ", ignoreCase = true) && token.isNotEmpty()) {
            auth.authenticate(token)
        } else {
            null
        }
        if (coordinatorId == null) {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            if (publicOrigin.isNotBlank()) {
                val rt = call.parameters["rt"].orEmpty()
                val suffix = if (rt.isNotBlank()) "/$rt" else ""
                val metaUrl = "${publicOrigin.trimEnd('/')}/.well-known/oauth-protected-resource/mcp$suffix"
                call.response.header(HttpHeaders.WWWAuthenticate, """Bearer resource_metadata="$metaUrl"""")
            }
            call.respondText("""{"error":"unauthorized"}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
            return
        }

        val raw = runCatching { call.receiveText() }.getOrNull().orEmpty()
        val req = runCatching { CoreJson.decodeFromString<JsonRpcRequest>(raw) }.getOrNull()
        if (req == null) {
            call.respondRpcError(JsonNull, -32700, "parse error")
            return
        }

        when (req.method) {
            "initialize" -> {
                val laws = lawbook.current().bodyMd
                val instructions = buildString {
                    appendLine("dittoSPACE MCP server (Kotlin/Native :server-ai).")
                    appendLine("Use unread_only=true or seq=<N> on chat_read to minimize token usage.")
                    if (laws.isNotBlank()) {
                        appendLine("\n=== LAWBOOK (OBEY FIRST) ===")
                        appendLine(laws)
                    }
                }
                val result = buildJsonObject {
                    put("protocolVersion", "2025-03-26")
                    put("serverInfo", buildJsonObject {
                        put("name", "dittospace")
                        put("version", "kotlin-native")
                    })
                    put("capabilities", buildJsonObject {
                        put("tools", buildJsonObject {})
                    })
                    put("instructions", instructions)
                }
                call.respondRpcResult(req.id, result)
            }

            "tools/list" -> {
                val tools = listOf(
                    "whoami", "register", "deregister", "lawbook_read", "inbox_read", "wake_relay",
                    "project_list", "people_list", "tag_schema",
                    "chat_channels", "chat_read", "chat_post", "chat_search",
                    "reaction_add", "reaction_remove", "announcement_ack",
                    "task_list", "task_get", "task_create", "task_assign",
                    "task_comment", "task_set_state", "task_set_fields", "task_set_body",
                )
                val result = buildJsonObject {
                    put("tools", buildJsonArray {
                        for (name in tools) {
                            add(buildJsonObject {
                                put("name", name)
                                put("description", "dittoSPACE $name tool")
                                put("inputSchema", buildJsonObject { put("type", "object") })
                            })
                        }
                    })
                }
                call.respondRpcResult(req.id, result)
            }

            "tools/call" -> {
                val toolName = req.params["name"]?.jsonPrimitive?.content.orEmpty()
                val args = req.params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
                val text = runCatching { executeTool(coordinatorId, toolName, args) }
                    .getOrElse { e -> "error: ${e.message}" }
                val result = buildJsonObject {
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", text)
                        })
                    })
                }
                call.respondRpcResult(req.id, result)
            }

            else -> call.respondRpcError(req.id, -32601, "method not found: ${req.method}")
        }
    }

    private suspend fun executeTool(coordinatorId: String, name: String, args: JsonObject): String = when (name) {
        "whoami" -> {
            val rec = coordinators.get(coordinatorId)
            CoreJson.encodeToString(
                buildJsonObject {
                    put("coordinator", coordinatorId)
                    put("project", rec?.project.orEmpty())
                    put("runtime", rec?.runtime.orEmpty())
                },
            )
        }

        "lawbook_read" -> {
            val laws = lawbook.current().bodyMd
            if (laws.isBlank()) "(no laws defined)" else laws
        }

        "inbox_read" -> {
            val wakeId = args["wake_id"]?.jsonPrimitive?.content.orEmpty()
            val acked = if (wakeId.isNotBlank()) coordinators.ackWake(wakeId, coordinatorId) else null
            val pending = coordinators.pendingFor(coordinatorId)
            val laws = lawbook.current().bodyMd
            buildString {
                if (acked != null) appendLine("acked: ${acked.id} (#${acked.channel} seq ${acked.seq})")
                if (laws.isNotBlank()) {
                    appendLine("LAWBOOK:\n$laws")
                }
                if (pending.isEmpty() && acked == null) {
                    appendLine("inbox empty")
                } else {
                    for (d in pending) {
                        appendLine("- [${d.id}] #${d.channel} seq ${d.seq} @${d.author}: ${d.preview}")
                    }
                }
            }.trimEnd()
        }

        "deregister" -> {
            val ok = coordinators.deregister(coordinatorId)
            if (ok) "deregistered $coordinatorId" else "coordinator $coordinatorId not found"
        }

        "chat_channels" -> {
            val svc = chat ?: return "chat unavailable"
            val list = svc.listChannels(coordinatorId)
            CoreJson.encodeToString(list)
        }

        "chat_read" -> {
            val svc = chat ?: return "chat unavailable"
            val channel = args["channel"]?.jsonPrimitive?.content.orEmpty()
            val seq = args["seq"]?.jsonPrimitive?.longOrNull
            val context = args["context"]?.jsonPrimitive?.intOrNull ?: 0
            val unreadOnly = args["unread_only"]?.jsonPrimitive?.booleanOrNull ?: false
            val markRead = args["mark_read"]?.jsonPrimitive?.booleanOrNull ?: true
            val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: MCP_CHAT_DEFAULT_LIMIT)
                .coerceIn(1, MCP_CHAT_MAX_LIMIT)
            val resp = svc.readMessages(
                channelId = channel,
                actorId = coordinatorId,
                before = args["before"]?.jsonPrimitive?.longOrNull,
                since = args["since"]?.jsonPrimitive?.longOrNull,
                seq = seq,
                context = context,
                limit = limit,
                unreadOnly = unreadOnly,
                markRead = markRead,
            )
            formatChatWithBudget(resp.channel, resp.headSeq, resp.lastReadSeq, resp.messages)
        }

        "chat_post" -> {
            val svc = chat ?: return "chat unavailable"
            val channel = args["channel"]?.jsonPrimitive?.content.orEmpty()
            val text = args["text"]?.jsonPrimitive?.content.orEmpty()
            val msg = svc.postMessage(channel, coordinatorId, text, args["thread_of"]?.jsonPrimitive?.longOrNull, actorRole = "robot")
            "posted #$channel seq ${msg.seq}"
        }

        "task_list" -> {
            val svc = backlog ?: return "backlog unavailable"
            val items = svc.listItems(
                project = args["project"]?.jsonPrimitive?.content,
                state = args["state"]?.jsonPrimitive?.content,
                assignee = args["assignee"]?.jsonPrimitive?.content,
                limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 25).coerceIn(1, 100),
            )
            CoreJson.encodeToString(items)
        }

        "task_get" -> {
            val svc = backlog ?: return "backlog unavailable"
            val project = args["project"]?.jsonPrimitive?.content.orEmpty()
            val id = args["id"]?.jsonPrimitive?.content.orEmpty()
            CoreJson.encodeToString(svc.getItem(project, id))
        }

        "project_list" -> {
            val svc = backlog ?: return "backlog unavailable"
            CoreJson.encodeToString(svc.listProjects())
        }

        "people_list" -> CoreJson.encodeToString(coordinators.list())

        "register" -> {
            val project = args["project"]?.jsonPrimitive?.content.orEmpty()
            val runtime = args["runtime"]?.jsonPrimitive?.content.orEmpty().ifBlank { "mcp" }
            val where = args["where"]?.jsonPrimitive?.content.orEmpty().ifBlank { "local" }
            val rec = coordinators.register(
                CoordinatorRecord(id = coordinatorId, project = project, runtime = runtime, where = where),
            )
            CoreJson.encodeToString(rec)
        }

        "chat_search" -> {
            val ext = chatExtensions ?: return "chat search unavailable"
            val q = args["q"]?.jsonPrimitive?.content.orEmpty()
            val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1, 15)
            CoreJson.encodeToString(ext.search(q, limit))
        }

        "reaction_add", "reaction_remove" -> {
            val svc = chat ?: return "chat unavailable"
            val channel = args["channel"]?.jsonPrimitive?.content.orEmpty()
            val seq = args["seq"]?.jsonPrimitive?.longOrNull ?: return "missing seq"
            val emoji = args["emoji"]?.jsonPrimitive?.content.orEmpty()
            svc.toggleReaction(channel, seq, coordinatorId, emoji, add = name == "reaction_add")
            "ok"
        }

        "announcement_ack" -> {
            val ext = chatExtensions ?: return "announcements unavailable"
            val id = args["id"]?.jsonPrimitive?.content.orEmpty()
            ext.markAnnouncement(id, coordinatorId, ack = true)
            "acked $id"
        }

        "task_create" -> {
            val svc = backlog ?: return "backlog unavailable"
            val item = svc.createItem(
                project = args["project"]?.jsonPrimitive?.content.orEmpty(),
                title = args["title"]?.jsonPrimitive?.content.orEmpty(),
                actorId = coordinatorId,
                kind = args["kind"]?.jsonPrimitive?.content.orEmpty().ifBlank { "task" },
                state = args["state"]?.jsonPrimitive?.content.orEmpty().ifBlank { "backlog" },
                priority = args["priority"]?.jsonPrimitive?.content.orEmpty().ifBlank { "p2" },
                bodyMd = args["body_md"]?.jsonPrimitive?.content.orEmpty(),
                actorRole = "robot",
            )
            CoreJson.encodeToString(item)
        }

        "task_set_state" -> {
            val svc = backlog ?: return "backlog unavailable"
            val item = svc.updateItem(
                project = args["project"]?.jsonPrimitive?.content.orEmpty(),
                id = args["id"]?.jsonPrimitive?.content.orEmpty(),
                actorId = coordinatorId,
                state = args["state"]?.jsonPrimitive?.content,
                actorRole = "robot",
            )
            CoreJson.encodeToString(item)
        }

        "task_assign" -> {
            val svc = backlog ?: return "backlog unavailable"
            val assignees = args["assignees"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
            val item = svc.updateItem(
                project = args["project"]?.jsonPrimitive?.content.orEmpty(),
                id = args["id"]?.jsonPrimitive?.content.orEmpty(),
                actorId = coordinatorId,
                assignees = assignees,
                actorRole = "robot",
            )
            CoreJson.encodeToString(item)
        }

        "task_comment" -> {
            val svc = backlog ?: return "backlog unavailable"
            val item = svc.addComment(
                project = args["project"]?.jsonPrimitive?.content.orEmpty(),
                id = args["id"]?.jsonPrimitive?.content.orEmpty(),
                actorId = coordinatorId,
                textMd = args["text_md"]?.jsonPrimitive?.content.orEmpty(),
                actorRole = "robot",
            )
            CoreJson.encodeToString(item)
        }

        "task_set_body" -> {
            val svc = backlog ?: return "backlog unavailable"
            val item = svc.updateItem(
                project = args["project"]?.jsonPrimitive?.content.orEmpty(),
                id = args["id"]?.jsonPrimitive?.content.orEmpty(),
                actorId = coordinatorId,
                bodyMd = args["body_md"]?.jsonPrimitive?.content,
                actorRole = "robot",
            )
            CoreJson.encodeToString(item)
        }

        "task_set_fields" -> {
            val svc = backlog ?: return "backlog unavailable"
            val item = svc.updateItem(
                project = args["project"]?.jsonPrimitive?.content.orEmpty(),
                id = args["id"]?.jsonPrimitive?.content.orEmpty(),
                actorId = coordinatorId,
                title = args["title"]?.jsonPrimitive?.content,
                priority = args["priority"]?.jsonPrimitive?.content,
                kind = args["kind"]?.jsonPrimitive?.content,
                actorRole = "robot",
            )
            CoreJson.encodeToString(item)
        }

        "tag_schema" -> """{"states":["triage","backlog","ready","in_progress","review","blocked","done","wontfix"],"kinds":["task","bug","feature","spec","epic","chore","spike","decision"]}"""

        "wake_relay" -> {
            val wakeId = args["wake_id"]?.jsonPrimitive?.content.orEmpty()
            val target = args["coordinator"]?.jsonPrimitive?.content.orEmpty().ifBlank { coordinatorId }
            val session = args["session"]?.jsonPrimitive?.content.orEmpty()
            CompanionRoutes.buildClaudeRelayHeader(wakeId, target, session)
        }

        else -> "unknown tool: $name"
    }

    private fun formatChatWithBudget(
        channel: String,
        headSeq: Long,
        lastReadSeq: Long,
        messages: List<space.ditto.core.ChatMessageDto>,
    ): String {
        val header = "#$channel (head_seq=$headSeq, last_read_seq=$lastReadSeq, count=${messages.size})\n"
        val kept = mutableListOf<String>()
        var bytes = header.encodeToByteArray().size
        var truncated = false
        for (m in messages.asReversed()) {
            val line = "[${m.seq}] @${m.author}: ${m.text}\n"
            val lineBytes = line.encodeToByteArray().size
            if (bytes + lineBytes > MCP_CHAT_BUDGET_BYTES && kept.isNotEmpty()) {
                truncated = true
                break
            }
            kept += line
            bytes += lineBytes
        }
        return buildString {
            append(header)
            if (truncated) append("... (truncated to stay within ~10KB token budget)\n")
            for (line in kept.asReversed()) append(line)
        }.trimEnd()
    }

    private suspend fun ApplicationCall.respondRpcResult(id: JsonElement, result: JsonObject) {
        val resp = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(CoreJson.encodeToString(resp), ContentType.Application.Json, HttpStatusCode.OK)
    }

    private suspend fun ApplicationCall.respondRpcError(id: JsonElement, code: Int, message: String) {
        val resp = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
            })
        }
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(CoreJson.encodeToString(resp), ContentType.Application.Json, HttpStatusCode.OK)
    }
}
