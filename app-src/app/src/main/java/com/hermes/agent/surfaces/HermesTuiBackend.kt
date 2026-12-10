package com.hermes.agent.surfaces

import com.hermes.agent.agent.HermesAgent
import com.hermes.agent.agent.TurnRequest
import com.hermes.agent.agent.TurnStatus
import com.hermes.agent.config.HermesConfig
import com.hermes.agent.core.SessionDB
import com.hermes.agent.core.SessionEntity
import com.hermes.agent.core.SessionManager
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.tools.InterruptBus
import com.hermes.agent.tools.ToolRegistry
import com.hermes.agent.tools.Toolsets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * [TuiGatewayBackend] ka asal Android roop — HermesApp wiring.
 *
 * Jo hissa app me asal me hai wahi chalta hai: sessions
 * (SessionManager/SessionDB), prompt (HermesAgent ka turn),
 * interrupt (InterruptBus), config padhna (HermesConfig —
 * sirf chunav ki jaankari, chaabi kabhi nahi), tools/toolsets
 * (ToolRegistry), model options (ProviderConfigStore ka
 * maujooda chunav — koi default nahi banaya jata).
 *
 * Jo nahi chalta woh default -32601 hi rehta hai (interface
 * ka vyavhaar): config.set (Settings hi chunav badalti hai —
 * is raaste se koi saved provider/model/key kabhi override
 * nahi hota), slash.exec (SlashDispatch §11 ki apni wiring
 * hai), steer/compress (agent loop me in-process seam abhi
 * nahi), complete.* (completion engine nahi).
 *
 * Prompt events: message.start + message.complete asal turn
 * ke aas-paas jate hain; streaming delta nakli nahi banaya
 * jata (agent ka streaming callback chat screen ka hai).
 */
class HermesTuiBackend(
    private val sessionManager: SessionManager,
    private val sessionDb: SessionDB,
    private val agent: HermesAgent,
    private val interruptBus: InterruptBus,
    private val hermesConfig: HermesConfig,
    private val providerConfigStore: ProviderConfigStore,
    private val toolRegistry: ToolRegistry
) : TuiGatewayBackend {

    override suspend fun capabilities(params: JsonObject): JsonObject = buildJsonObject {
        put("platform", "android")
        put("transport", "in-process")
        put(
            "methods",
            buildJsonArray {
                add(JsonPrimitive("gateway.capabilities"))
                add(JsonPrimitive("session.create"))
                add(JsonPrimitive("session.list"))
                add(JsonPrimitive("session.active_list"))
                add(JsonPrimitive("session.history"))
                add(JsonPrimitive("session.info"))
                add(JsonPrimitive("session.usage"))
                add(JsonPrimitive("session.title"))
                add(JsonPrimitive("session.delete"))
                add(JsonPrimitive("session.close"))
                add(JsonPrimitive("session.interrupt"))
                add(JsonPrimitive("session.branch"))
                add(JsonPrimitive("prompt.submit"))
                add(JsonPrimitive("config.get"))
                add(JsonPrimitive("config.show"))
                add(JsonPrimitive("tools.list"))
                add(JsonPrimitive("toolsets.list"))
                add(JsonPrimitive("model.options"))
            }
        )
    }

    override suspend fun createSession(params: JsonObject): JsonObject {
        val sessionId = SessionDB.newSessionId()
        val source = params.stringOrNull("source") ?: "tui"
        sessionDb.sessionDao().insertSession(
            SessionEntity(
                id = sessionId,
                source = source,
                title = params.stringOrNull("title"),
                startedAt = System.currentTimeMillis() / 1000.0
            )
        )
        return buildJsonObject {
            put("session_id", sessionId)
            put("source", source)
        }
    }

    override suspend fun listSessions(params: JsonObject): JsonObject {
        val limit = params.intOrNull("limit") ?: 50
        val sessions = sessionManager.listRecent(limit)
        return buildJsonObject {
            put("sessions", buildJsonArray { sessions.forEach { add(it.toJson()) } })
        }
    }

    override suspend fun activeSessions(params: JsonObject): JsonObject {
        val limit = params.intOrNull("limit") ?: 50
        val sessions = sessionManager.listRecent(limit).filter { it.endedAt == null }
        return buildJsonObject {
            put("sessions", buildJsonArray { sessions.forEach { add(it.toJson()) } })
        }
    }

    override suspend fun sessionHistory(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        val messages = sessionManager.getMessages(sessionId)
        return buildJsonObject {
            put("session_id", sessionId)
            put("messages", buildJsonArray {
                messages.forEach { message ->
                    add(buildJsonObject {
                        put("id", message.id)
                        put("role", message.role)
                        put("content", message.content ?: "")
                        put("created_at", message.timestamp)
                    })
                }
            })
        }
    }

    override suspend fun sessionInfo(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        val session = sessionManager.getSession(sessionId)
            ?: throw TuiRpcException(TuiRpcCodes.INVALID_PARAMS, "session not found: $sessionId")
        return session.toJson()
    }

    override suspend fun sessionUsage(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        val totals = sessionManager.getTotalModelUsage(sessionId)
        return buildJsonObject {
            put("session_id", sessionId)
            put("api_calls", totals.apiCallCount)
            put("input_tokens", totals.inputTokens)
            put("output_tokens", totals.outputTokens)
            put("estimated_cost_usd", totals.estimatedCostUsd)
            put("actual_cost_usd", totals.actualCostUsd)
        }
    }

    override suspend fun setSessionTitle(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        val title = params.stringOrNull("title")
        sessionManager.renameSession(sessionId, title)
        return buildJsonObject {
            put("session_id", sessionId)
            put("title", title ?: "")
        }
    }

    override suspend fun deleteSession(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        sessionManager.deleteSession(sessionId)
        return buildJsonObject { put("session_id", sessionId) }
    }

    override suspend fun closeSession(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        sessionManager.endSession(sessionId, "tui_close")
        return buildJsonObject { put("session_id", sessionId) }
    }

    override suspend fun interruptSession(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        interruptBus.interrupt(sessionId)
        return buildJsonObject { put("session_id", sessionId) }
    }

    override suspend fun branchSession(params: JsonObject): JsonObject {
        val sessionId = params.requireSessionId()
        val newId = sessionManager.forkSession(sessionId)
            ?: throw TuiRpcException(TuiRpcCodes.INVALID_PARAMS, "session not found: $sessionId")
        return buildJsonObject {
            put("session_id", newId)
            put("parent_session_id", sessionId)
        }
    }

    override suspend fun submitPrompt(params: JsonObject, events: TuiEventSink): JsonObject {
        val sessionId = params.requireSessionId()
        val text = params.stringOrNull("text") ?: params.stringOrNull("prompt")
            ?: throw TuiRpcException(TuiRpcCodes.INVALID_PARAMS, "text is required")
        events.emit(sessionId, TuiEventNames.MESSAGE_START, buildJsonObject {
            put("session_id", sessionId)
        })
        val result = agent.runConversation(
            TurnRequest(sessionId = sessionId, userText = text, source = "tui")
        )
        val reply = result.finalMessage?.content.orEmpty()
        events.emit(sessionId, TuiEventNames.MESSAGE_COMPLETE, buildJsonObject {
            put("session_id", sessionId)
            put("content", reply)
            put("status", result.status.name.lowercase())
        })
        return buildJsonObject {
            put("session_id", sessionId)
            put("status", result.status.name.lowercase())
            put("content", reply)
            if (result.error != null) put("error", result.error)
            put("failed", result.status == TurnStatus.Failed)
        }
    }

    override suspend fun getConfig(params: JsonObject): JsonElement {
        val key = params.stringOrNull("key")
        return if (key.isNullOrBlank()) {
            configSummary()
        } else {
            hermesConfig.get(key) ?: JsonNull
        }
    }

    override suspend fun showConfig(params: JsonObject): JsonObject = configSummary()

    override suspend fun listTools(params: JsonObject): JsonObject = buildJsonObject {
        put("tools", buildJsonArray {
            toolRegistry.available().forEach { tool ->
                add(buildJsonObject {
                    put("name", tool.name)
                    put("description", tool.description)
                    put("toolsets", buildJsonArray { tool.toolsets.forEach { add(JsonPrimitive(it)) } })
                })
            }
        })
    }

    override suspend fun listToolsets(params: JsonObject): JsonObject = buildJsonObject {
        put("toolsets", buildJsonArray {
            Toolsets.ALL.forEach { add(JsonPrimitive(it)) }
        })
    }

    override suspend fun modelOptions(params: JsonObject): JsonObject {
        // Sirf maujooda chunav — koi default/model-list ka
        // daava nahi (asal options provider catalog se aate
        // hain; woh catalog yaha seam ke peeche nahi hai).
        return buildJsonObject {
            put("provider", providerConfigStore.getSelectedProviderId() ?: "")
            put("model", providerConfigStore.getSelectedModel() ?: "")
        }
    }

    /** Config ka saar — sirf chunav/pehchan, chaabi kabhi nahi. */
    private fun configSummary(): JsonObject {
        val providerId = providerConfigStore.getSelectedProviderId()
        return buildJsonObject {
            put("provider", providerId ?: "")
            put("model", providerConfigStore.getSelectedModel() ?: "")
            put(
                "base_url",
                providerId?.let { providerConfigStore.getBaseUrlOverride(it) } ?: ""
            )
        }
    }

    private fun SessionEntity.toJson(): JsonObject = buildJsonObject {
        put("session_id", id)
        put("id", id)
        put("source", source)
        put("title", title ?: "")
        put("started_at", startedAt)
        if (endedAt != null) put("ended_at", endedAt)
        put("message_count", messageCount)
        put("tool_call_count", toolCallCount)
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
}
