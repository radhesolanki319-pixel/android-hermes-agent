package com.hermes.agent.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * MCP server — Hermes khud MCP server banke dusre programs ko auzaar de.
 *
 * Asal: `mcp_serve.py` (728 lines) — 10 tools + EventBridge, stdio par
 * JSON-RPC. Android form: gateway route (Ktor) par JSON-RPC — koi alag
 * stdio process nahi; desktop client `adb reverse` se judta hai.
 *
 * 10 tools (asal naam):
 * - `sessions_list` — gateway sessions ki list
 * - `session_get` — ek session ka detail
 * - `session_send` — session me message bhejo (user turn)
 * - `session_send_text` — session me text bhejo (tool result jaisa)
 * - `session_send_approve` — pending approval ko approve karo
 * - `session_send_interrupt` — chal raha turn roko
 * - `session_history` — session ke messages
 * - `sessions_stats` — session statistics
 * - `gateway_ping` — gateway zinda hai?
 * - `gateway_about` — gateway ke baare me (version, capabilities)
 *
 * EventBridge: SessionDB ko har 200ms poll karo, naye events queue me
 * (limit 1000), cursor-based `events` stream.
 */

/** Gateway session ka chhota roop (asal `session` row). */
data class McpGatewaySession(
    val id: String,
    val title: String,
    val status: String,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val messageCount: Int,
)

/** Ek session message (asal SessionDB row). */
data class McpGatewayMessage(
    val id: Long,
    val sessionId: String,
    val role: String,
    val content: String,
    val createdAtMillis: Long,
)

/** Session statistics (asal `sessions_stats`). */
data class McpGatewayStats(
    val totalSessions: Int,
    val activeSessions: Int,
    val totalMessages: Int,
    val uptimeMillis: Long,
)

/**
 * Session store seam — native `SessionDB.getMessages` + gateway session
 * index se judta hai. Asal `mcp_serve.py` SessionDB + gateway ko seedha
 * padhta hai; yaha seam hai taaki server bina gateway ke bhi test ho sake.
 */
interface McpServerSessionStore {
    fun listSessions(limit: Int = 50, offset: Int = 0): List<McpGatewaySession>
    fun getSession(sessionId: String): McpGatewaySession?
    fun getMessages(sessionId: String, limit: Int = 100, offset: Int = 0): List<McpGatewayMessage>
    fun sendMessage(sessionId: String, content: String, role: String = "user"): Boolean
    fun approveSession(sessionId: String, approvalId: String, approved: Boolean): Boolean
    fun interruptSession(sessionId: String): Boolean
    fun stats(): McpGatewayStats
    /** Naye events — `sinceCursor` ke baad (EventBridge poll). */
    fun eventsSince(cursor: Long, limit: Int = 100): Pair<List<McpServerEvent>, Long>
}

/** EventBridge event — asal `events` stream ka ek item. */
data class McpServerEvent(
    val cursor: Long,
    val type: String,
    val sessionId: String?,
    val payload: JsonObject,
)

/** In-memory session store (tests / bina SessionDB ke). */
class InMemoryMcpServerSessionStore : McpServerSessionStore {
    private val sessions = mutableMapOf<String, McpGatewaySession>()
    private val messages = mutableMapOf<String, MutableList<McpGatewayMessage>>()
    private var nextMessageId = 1L
    private var nextCursor = 1L
    private val events = mutableListOf<McpServerEvent>()

    fun addSession(session: McpGatewaySession) {
        sessions[session.id] = session
        messages.getOrPut(session.id) { mutableListOf() }
    }

    override fun listSessions(limit: Int, offset: Int): List<McpGatewaySession> {
        return sessions.values.sortedByDescending { it.updatedAtMillis }
            .drop(offset).take(limit)
    }

    override fun getSession(sessionId: String): McpGatewaySession? = sessions[sessionId]

    override fun getMessages(sessionId: String, limit: Int, offset: Int): List<McpGatewayMessage> {
        return (messages[sessionId] ?: emptyList()).drop(offset).take(limit)
    }

    override fun sendMessage(sessionId: String, content: String, role: String): Boolean {
        val session = sessions[sessionId] ?: return false
        val msg = McpGatewayMessage(
            id = nextMessageId++,
            sessionId = sessionId,
            role = role,
            content = content,
            createdAtMillis = System.currentTimeMillis(),
        )
        messages.getOrPut(sessionId) { mutableListOf() }.add(msg)
        sessions[sessionId] = session.copy(
            messageCount = session.messageCount + 1,
            updatedAtMillis = System.currentTimeMillis(),
        )
        pushEvent("message", sessionId, buildJsonObject {
            put("role", role)
            put("content", content)
        })
        return true
    }

    override fun approveSession(sessionId: String, approvalId: String, approved: Boolean): Boolean {
        if (sessionId !in sessions) return false
        pushEvent("approval", sessionId, buildJsonObject {
            put("approvalId", approvalId)
            put("approved", approved)
        })
        return true
    }

    override fun interruptSession(sessionId: String): Boolean {
        if (sessionId !in sessions) return false
        pushEvent("interrupt", sessionId, buildJsonObject { })
        return true
    }

    override fun stats(): McpGatewayStats {
        return McpGatewayStats(
            totalSessions = sessions.size,
            activeSessions = sessions.values.count { it.status == "active" },
            totalMessages = messages.values.sumOf { it.size },
            uptimeMillis = 0,
        )
    }

    override fun eventsSince(cursor: Long, limit: Int): Pair<List<McpServerEvent>, Long> {
        val found = events.filter { it.cursor > cursor }.take(limit)
        val newCursor = found.lastOrNull()?.cursor ?: cursor
        return found to newCursor
    }

    private fun pushEvent(type: String, sessionId: String?, payload: JsonObject) {
        val cursor = nextCursor++
        events.add(McpServerEvent(cursor, type, sessionId, payload))
        if (events.size > MCP_SERVER_EVENT_QUEUE_LIMIT) {
            events.removeAt(0)
        }
    }
}

/** EventBridge poll interval — asal 200ms. */
const val MCP_SERVER_EVENT_POLL_INTERVAL_MILLIS: Long = 200

/** Event queue limit — asal 1000. */
const val MCP_SERVER_EVENT_QUEUE_LIMIT: Int = 1000

private val serverJson = Json { ignoreUnknownKeys = true }

/**
 * EventBridge — asal `EventBridge`: SessionDB ko har 200ms poll karo,
 * naye events ko queue me rakho (limit 1000). Cursor-based.
 */
class McpServerEventBridge(
    private val store: McpServerSessionStore,
    private val scope: CoroutineScope? = null,
) {
    private var cursor: Long = 0
    private val queue = ArrayDeque<McpServerEvent>()
    private var pollJob: Job? = null

    /** Poll loop shuru karo (gateway route ke peeche). */
    fun start() {
        val jobScope = scope ?: return
        pollJob?.cancel()
        pollJob = jobScope.launch {
            while (isActive) {
                delay(MCP_SERVER_EVENT_POLL_INTERVAL_MILLIS)
                pollOnce()
            }
        }
    }

    /** Ek poll — naye events queue me. */
    fun pollOnce(): List<McpServerEvent> {
        val (found, newCursor) = store.eventsSince(cursor, MCP_SERVER_EVENT_QUEUE_LIMIT)
        cursor = newCursor
        for (event in found) {
            queue.addLast(event)
            if (queue.size > MCP_SERVER_EVENT_QUEUE_LIMIT) queue.removeFirst()
        }
        return found
    }

    /** Queue se events lo (cursor ke baad). */
    fun eventsSince(cursor: Long, limit: Int = 100): List<McpServerEvent> {
        return queue.filter { it.cursor > cursor }.take(limit)
    }

    fun currentCursor(): Long = cursor

    fun stop() {
        pollJob?.cancel()
    }
}

// ── Server ───────────────────────────────────────────────────────────

/** MCP server info — `initialize` result me. */
data class McpServerInfo(
    val name: String = "hermes-agent",
    val version: String = "0.1.0",
)

/**
 * MCP server — JSON-RPC dispatch + 10 tools.
 *
 * `handleRequest(JsonObject)` gateway route se call hota hai (Ktor POST
 * `/mcp` ya `/v1/mcp` — route registration pending wiring me hai).
 * Stdio par nahi chalta — Android form gateway route hai.
 */
class McpServer(
    private val store: McpServerSessionStore,
    private val info: McpServerInfo = McpServerInfo(),
    private val eventBridge: McpServerEventBridge? = null,
    private val gatewayVersion: String = "0.1.0",
    private val startedAtMillis: Long = System.currentTimeMillis(),
) {
    /** Server ke 10 tools ki list (asal `mcp_serve.py` ke naam). */
    fun toolList(): List<McpToolInfo> = listOf(
        McpToolInfo(
            name = "sessions_list",
            description = "List gateway sessions (most recent first)",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max sessions to return (default 50)")
                    })
                    put("offset", buildJsonObject {
                        put("type", "integer")
                        put("description", "Offset for pagination (default 0)")
                    })
                })
            },
        ),
        McpToolInfo(
            name = "session_get",
            description = "Get details of one gateway session",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("session_id", buildJsonObject {
                        put("type", "string")
                        put("description", "Session id")
                    })
                })
                put("required", JsonArray(listOf(JsonPrimitive("session_id"))))
            },
        ),
        McpToolInfo(
            name = "session_send",
            description = "Send a user message to a gateway session",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("session_id", buildJsonObject { put("type", "string") })
                    put("content", buildJsonObject { put("type", "string") })
                })
                put("required", JsonArray(listOf(JsonPrimitive("session_id"), JsonPrimitive("content"))))
            },
        ),
        McpToolInfo(
            name = "session_send_text",
            description = "Send text to a gateway session (as a tool-result style message)",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("session_id", buildJsonObject { put("type", "string") })
                    put("content", buildJsonObject { put("type", "string") })
                })
                put("required", JsonArray(listOf(JsonPrimitive("session_id"), JsonPrimitive("content"))))
            },
        ),
        McpToolInfo(
            name = "session_send_approve",
            description = "Approve or deny a pending approval in a session",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("session_id", buildJsonObject { put("type", "string") })
                    put("approval_id", buildJsonObject { put("type", "string") })
                    put("approved", buildJsonObject { put("type", "boolean") })
                })
                put("required", JsonArray(listOf(
                    JsonPrimitive("session_id"), JsonPrimitive("approval_id"), JsonPrimitive("approved"),
                )))
            },
        ),
        McpToolInfo(
            name = "session_send_interrupt",
            description = "Interrupt the running turn in a session",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("session_id", buildJsonObject { put("type", "string") })
                })
                put("required", JsonArray(listOf(JsonPrimitive("session_id"))))
            },
        ),
        McpToolInfo(
            name = "session_history",
            description = "Get message history of a gateway session",
            inputSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("session_id", buildJsonObject { put("type", "string") })
                    put("limit", buildJsonObject { put("type", "integer") })
                    put("offset", buildJsonObject { put("type", "integer") })
                })
                put("required", JsonArray(listOf(JsonPrimitive("session_id"))))
            },
        ),
        McpToolInfo(
            name = "sessions_stats",
            description = "Get gateway session statistics",
            inputSchema = EMPTY_OBJECT_SCHEMA,
        ),
        McpToolInfo(
            name = "gateway_ping",
            description = "Check the gateway is alive",
            inputSchema = EMPTY_OBJECT_SCHEMA,
        ),
        McpToolInfo(
            name = "gateway_about",
            description = "About this gateway (version, capabilities)",
            inputSchema = EMPTY_OBJECT_SCHEMA,
        ),
    )

    /** Ek JSON-RPC request handle karo → wire JSON string (gateway route se). */
    fun handleRequest(request: JsonObject): String {
        val method = request["method"]?.jsonPrimitive?.contentOrNull ?: ""
        val id = request["id"]
        val params = (request["params"] as? JsonObject) ?: buildJsonObject { }
        return when (method) {
            "initialize" -> {
                val result = buildJsonObject {
                    put("protocolVersion", LATEST_PROTOCOL_VERSION)
                    put("capabilities", buildJsonObject {
                        put("tools", buildJsonObject { put("listChanged", false) })
                    })
                    put("serverInfo", buildJsonObject {
                        put("name", info.name)
                        put("version", info.version)
                    })
                }
                mcpBuildResult(id, result)
            }
            "notifications/initialized", "notifications/cancelled" -> {
                // Notification — koi jawab nahi (gateway route 202 + khaali body deta hai).
                ""
            }
            "ping" -> mcpBuildResult(id, buildJsonObject { })
            "tools/list" -> {
                val tools = toolList().map { tool ->
                    buildJsonObject {
                        put("name", tool.name)
                        put("description", tool.description)
                        put("inputSchema", tool.inputSchema)
                    }
                }
                mcpBuildResult(id, buildJsonObject {
                    put("tools", JsonArray(tools))
                })
            }
            "tools/call" -> {
                val name = params["name"]?.jsonPrimitive?.contentOrNull ?: ""
                val args = (params["arguments"] as? JsonObject) ?: buildJsonObject { }
                val result = callTool(name, args)
                mcpBuildResult(id, result)
            }
            "resources/list" -> mcpBuildResult(id, buildJsonObject {
                put("resources", JsonArray(emptyList()))
            })
            "prompts/list" -> mcpBuildResult(id, buildJsonObject {
                put("prompts", JsonArray(emptyList()))
            })
            else -> mcpBuildError(id, JSONRPC_METHOD_NOT_FOUND, "Method not found: $method")
        }
    }

    /** 10 tools me se ek chalao → `CallToolResult` JSON. */
    fun callTool(name: String, args: JsonObject): JsonObject {
        fun argString(key: String): String =
            args[key]?.jsonPrimitive?.contentOrNull ?: ""
        fun argInt(key: String, default: Int): Int =
            args[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: default
        fun argBool(key: String, default: Boolean): Boolean =
            args[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: default

        fun textResult(text: String, isError: Boolean = false): JsonObject {
            return buildJsonObject {
                put("content", JsonArray(listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", text)
                    },
                )))
                put("isError", isError)
            }
        }

        return when (name) {
            "sessions_list" -> {
                val sessions = store.listSessions(
                    limit = argInt("limit", 50),
                    offset = argInt("offset", 0),
                )
                val arr = JsonArray(sessions.map { s ->
                    buildJsonObject {
                        put("id", s.id)
                        put("title", s.title)
                        put("status", s.status)
                        put("created_at", s.createdAtMillis / 1000L)
                        put("updated_at", s.updatedAtMillis / 1000L)
                        put("message_count", s.messageCount)
                    }
                })
                textResult(serverJson.encodeToString(JsonElement.serializer(), arr))
            }
            "session_get" -> {
                val session = store.getSession(argString("session_id"))
                    ?: return textResult("Session not found: ${argString("session_id")}", isError = true)
                textResult(serverJson.encodeToString(JsonElement.serializer(), buildJsonObject {
                    put("id", session.id)
                    put("title", session.title)
                    put("status", session.status)
                    put("created_at", session.createdAtMillis / 1000L)
                    put("updated_at", session.updatedAtMillis / 1000L)
                    put("message_count", session.messageCount)
                }))
            }
            "session_send", "session_send_text" -> {
                val ok = store.sendMessage(
                    argString("session_id"),
                    argString("content"),
                    role = if (name == "session_send_text") "tool" else "user",
                )
                if (!ok) return textResult("Session not found: ${argString("session_id")}", isError = true)
                textResult("Message sent to session ${argString("session_id")}")
            }
            "session_send_approve" -> {
                val ok = store.approveSession(
                    argString("session_id"),
                    argString("approval_id"),
                    argBool("approved", false),
                )
                if (!ok) return textResult("Session not found: ${argString("session_id")}", isError = true)
                textResult("Approval ${argString("approval_id")} ${if (argBool("approved", false)) "approved" else "denied"}")
            }
            "session_send_interrupt" -> {
                val ok = store.interruptSession(argString("session_id"))
                if (!ok) return textResult("Session not found: ${argString("session_id")}", isError = true)
                textResult("Interrupt sent to session ${argString("session_id")}")
            }
            "session_history" -> {
                val messages = store.getMessages(
                    argString("session_id"),
                    limit = argInt("limit", 100),
                    offset = argInt("offset", 0),
                )
                val arr = JsonArray(messages.map { m ->
                    buildJsonObject {
                        put("id", m.id)
                        put("session_id", m.sessionId)
                        put("role", m.role)
                        put("content", m.content)
                        put("created_at", m.createdAtMillis / 1000L)
                    }
                })
                textResult(serverJson.encodeToString(JsonElement.serializer(), arr))
            }
            "sessions_stats" -> {
                val stats = store.stats()
                textResult(serverJson.encodeToString(JsonElement.serializer(), buildJsonObject {
                    put("total_sessions", stats.totalSessions)
                    put("active_sessions", stats.activeSessions)
                    put("total_messages", stats.totalMessages)
                    put("uptime_ms", System.currentTimeMillis() - startedAtMillis)
                }))
            }
            "gateway_ping" -> {
                textResult(serverJson.encodeToString(JsonElement.serializer(), buildJsonObject {
                    put("status", "ok")
                    put("service", "hermes-agent")
                    put("time_ms", System.currentTimeMillis())
                }))
            }
            "gateway_about" -> {
                textResult(serverJson.encodeToString(JsonElement.serializer(), buildJsonObject {
                    put("name", info.name)
                    put("version", gatewayVersion)
                    put("protocol_versions", JsonArray(listOf(
                        JsonPrimitive(LATEST_PROTOCOL_VERSION),
                        JsonPrimitive(STATELESS_PROTOCOL_VERSION),
                    )))
                    put("tools", JsonArray(toolList().map { JsonPrimitive(it.name) }))
                    put("transport", "gateway-route")
                }))
            }
            else -> textResult("Unknown tool: $name", isError = true)
        }
    }
}
