package com.hermes.agent.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * ACP protocol ke wire shapes — asal `acp.schema` ka Kotlin roop.
 *
 * Yaha koi @Serializable data class nahi hai: ACP clients (Zed, Claude
 * Code, OpenCode, Pi) alag-alag fields bhejte hain, aur asal server bhi
 * har field ko haath se padhta hai. Isliye sab kuch JsonObject se banta
 * hai — naya field aane par purana code nahi toot-ta.
 *
 * Session-update ka tag hi uski pehchan hai (jaise asal `session_update`
 * string): `agent_message_chunk`, `agent_thought_chunk`,
 * `user_message_chunk`, `tool_call`, `tool_call_update`, `plan`,
 * `usage_update`, `available_commands_update`, `session_info_update`.
 */

/** ACP prompt content block — asal `acp_adapter/content.py` ka PromptBlock. */
sealed interface AcpPromptBlock {
    data class Text(val text: String) : AcpPromptBlock
    data class Image(val data: String?, val uri: String?, val mimeType: String?) : AcpPromptBlock
    data class Audio(val data: String?, val uri: String?, val mimeType: String?) : AcpPromptBlock
    /** Resource link — uri/name/title/mimeType; body client se nahi aata. */
    data class ResourceLink(val uri: String, val name: String?, val title: String?, val mimeType: String?) : AcpPromptBlock
    /** Embedded resource — text ya base64 blob, uri ke saath. */
    data class EmbeddedResource(
        val uri: String,
        val mimeType: String?,
        val text: String?,
        val blob: String?,
    ) : AcpPromptBlock
}

/** ACP client se aaye prompt blocks ko parse karo (galat block chhodo). */
fun parsePromptBlocks(raw: JsonArray?): List<AcpPromptBlock> {
    if (raw == null) return emptyList()
    val out = ArrayList<AcpPromptBlock>()
    for (element in raw) {
        val obj = element as? JsonObject ?: continue
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
        when (type) {
            "text" -> {
                val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: ""
                out += AcpPromptBlock.Text(text)
            }
            "image" -> out += AcpPromptBlock.Image(
                data = obj["data"]?.jsonPrimitive?.contentOrNull,
                uri = obj["uri"]?.jsonPrimitive?.contentOrNull,
                mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull,
            )
            "audio" -> out += AcpPromptBlock.Audio(
                data = obj["data"]?.jsonPrimitive?.contentOrNull,
                uri = obj["uri"]?.jsonPrimitive?.contentOrNull,
                mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull,
            )
            "resource_link" -> {
                val uri = obj["uri"]?.jsonPrimitive?.contentOrNull ?: continue
                out += AcpPromptBlock.ResourceLink(
                    uri = uri,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull,
                    title = obj["title"]?.jsonPrimitive?.contentOrNull,
                    mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull,
                )
            }
            "resource" -> {
                val resource = obj["resource"] as? JsonObject ?: continue
                out += AcpPromptBlock.EmbeddedResource(
                    uri = resource["uri"]?.jsonPrimitive?.contentOrNull ?: "",
                    mimeType = resource["mime_type"]?.jsonPrimitive?.contentOrNull,
                    text = resource["text"]?.jsonPrimitive?.contentOrNull,
                    blob = resource["blob"]?.jsonPrimitive?.contentOrNull,
                )
            }
            else -> {
                // Anjaan block — asal ki tarah chup-chaap chhodo, turn mat roko.
            }
        }
    }
    return out
}

/** MCP server config — asal `_mcp_server_config` (stdio/http/sse). */
data class AcpMcpServer(
    val name: String,
    val kind: String,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

/** ACP client se aaye mcp_servers list ko parse karo. */
fun parseMcpServers(raw: JsonArray?): List<AcpMcpServer> {
    if (raw == null) return emptyList()
    val out = ArrayList<AcpMcpServer>()
    for (element in raw) {
        val obj = element as? JsonObject ?: continue
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: continue
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "stdio"
        when (type) {
            "stdio" -> {
                val envObj = obj["env"] as? JsonArray
                val env = LinkedHashMap<String, String>()
                envObj?.forEach { item ->
                    val entry = item as? JsonObject ?: return@forEach
                    val key = entry["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    env[key] = entry["value"]?.jsonPrimitive?.contentOrNull ?: ""
                }
                out += AcpMcpServer(
                    name = name,
                    kind = "stdio",
                    command = obj["command"]?.jsonPrimitive?.contentOrNull,
                    args = (obj["args"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                    env = env,
                )
            }
            "http", "sse" -> {
                val headersObj = obj["headers"] as? JsonArray
                val headers = LinkedHashMap<String, String>()
                headersObj?.forEach { item ->
                    val entry = item as? JsonObject ?: return@forEach
                    val key = entry["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    headers[key] = entry["value"]?.jsonPrimitive?.contentOrNull ?: ""
                }
                out += AcpMcpServer(
                    name = name,
                    kind = type,
                    url = obj["url"]?.jsonPrimitive?.contentOrNull,
                    headers = headers,
                )
            }
            else -> {
                // Anjaan transport — chhodo, session mat roko.
            }
        }
    }
    return out
}

/** ACP session-update builders — har ek ka `sessionUpdate` tag hi pehchan hai. */
object AcpUpdates {

    /** Assistant ke jawab ka tukda (`agent_message_chunk`). */
    fun agentMessageChunk(text: String, messageId: String? = null, meta: JsonObject? = null): JsonObject =
        buildJsonObject {
            put("sessionUpdate", JsonPrimitive("agent_message_chunk"))
            put("content", buildJsonObject {
                put("type", JsonPrimitive("text"))
                put("text", JsonPrimitive(text))
            })
            if (messageId != null) put("messageId", JsonPrimitive(messageId))
            if (meta != null) put("_meta", meta)
        }

    /** Assistant ki soch ka tukda (`agent_thought_chunk`). */
    fun agentThoughtChunk(text: String, messageId: String? = null): JsonObject =
        buildJsonObject {
            put("sessionUpdate", JsonPrimitive("agent_thought_chunk"))
            put("content", buildJsonObject {
                put("type", JsonPrimitive("text"))
                put("text", JsonPrimitive(text))
            })
            if (messageId != null) put("messageId", JsonPrimitive(messageId))
        }

    /** User ke message ka tukda (`user_message_chunk`) — queue replay me. */
    fun userMessageChunk(text: String, meta: JsonObject? = null): JsonObject =
        buildJsonObject {
            put("sessionUpdate", JsonPrimitive("user_message_chunk"))
            put("content", buildJsonObject {
                put("type", JsonPrimitive("text"))
                put("text", JsonPrimitive(text))
            })
            if (meta != null) put("_meta", meta)
        }

    /** Tool call shuru (`tool_call` — status `pending`). */
    fun toolCallStart(
        toolCallId: String,
        title: String,
        kind: String,
        content: JsonArray? = null,
        locations: JsonArray? = null,
        rawInput: JsonElement? = null,
    ): JsonObject = buildJsonObject {
        put("sessionUpdate", JsonPrimitive("tool_call"))
        put("toolCallId", JsonPrimitive(toolCallId))
        put("title", JsonPrimitive(title))
        put("kind", JsonPrimitive(kind))
        put("status", JsonPrimitive("pending"))
        if (content != null) put("content", content)
        if (locations != null) put("locations", locations)
        if (rawInput != null) put("rawInput", rawInput)
    }

    /** Tool call ka natija (`tool_call_update` — completed/failed). */
    fun toolCallUpdate(
        toolCallId: String,
        kind: String,
        status: String,
        content: JsonArray? = null,
        rawOutput: JsonElement? = null,
    ): JsonObject = buildJsonObject {
        put("sessionUpdate", JsonPrimitive("tool_call_update"))
        put("toolCallId", JsonPrimitive(toolCallId))
        put("kind", JsonPrimitive(kind))
        put("status", JsonPrimitive(status))
        if (content != null) put("content", content)
        if (rawOutput != null) put("rawOutput", rawOutput)
    }

    /** Plan update (`plan`) — todo list ka ACP roop. */
    fun planUpdate(entries: List<Triple<String, String, String>>): JsonObject = buildJsonObject {
        put("sessionUpdate", JsonPrimitive("plan"))
        put("entries", buildJsonArray {
            for ((content, priority, status) in entries) {
                add(buildJsonObject {
                    put("content", JsonPrimitive(content))
                    put("priority", JsonPrimitive(priority))
                    put("status", JsonPrimitive(status))
                })
            }
        })
    }

    /** Context dabav (`usage_update`) — size = window, used = andaza. */
    fun usageUpdate(size: Int, used: Int): JsonObject = buildJsonObject {
        put("sessionUpdate", JsonPrimitive("usage_update"))
        put("size", JsonPrimitive(size))
        put("used", JsonPrimitive(used))
    }

    /** Slash commands ka vigyapan (`available_commands_update`). */
    fun availableCommandsUpdate(commands: List<AcpSlashCommand>): JsonObject = buildJsonObject {
        put("sessionUpdate", JsonPrimitive("available_commands_update"))
        put("availableCommands", buildJsonArray {
            for (command in commands) {
                add(buildJsonObject {
                    put("name", JsonPrimitive(command.name))
                    put("description", JsonPrimitive(command.description))
                    if (command.inputHint != null) {
                        put("input", buildJsonObject {
                            put("hint", JsonPrimitive(command.inputHint))
                        })
                    }
                })
            }
        })
    }

    /** Session ki jaankari badli (`session_info_update`) — title/provenance. */
    fun sessionInfoUpdate(title: String?, updatedAtIso: String, meta: JsonObject?): JsonObject =
        buildJsonObject {
            put("sessionUpdate", JsonPrimitive("session_info_update"))
            if (title != null) put("title", JsonPrimitive(title))
            put("updatedAt", JsonPrimitive(updatedAtIso))
            if (meta != null) put("_meta", meta)
        }

    /** ACP tool content ka text block. */
    fun textContent(text: String): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("text"))
        put("text", JsonPrimitive(text))
    }

    /** ACP tool content ka diff block (purana/naya text). */
    fun diffContent(path: String, oldText: String?, newText: String): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("diff"))
        put("path", JsonPrimitive(path))
        if (oldText != null) put("oldText", JsonPrimitive(oldText))
        put("newText", JsonPrimitive(newText))
    }

    /** Tool call ki jagah (file + line). */
    fun toolCallLocation(path: String, line: Int?): JsonObject = buildJsonObject {
        put("path", JsonPrimitive(path))
        if (line != null) put("line", JsonPrimitive(line))
    }
}

/** Slash command ka vigyapan — asal commands.py ka _COMMANDS table. */
data class AcpSlashCommand(
    val name: String,
    val description: String,
    val inputHint: String? = null,
)

/** ACP auth method — asal auth.py: provider wala + terminal setup wala. */
data class AcpAuthMethod(
    val id: String,
    val name: String,
    val description: String,
    val type: String = "agent",
)

/** ACP model row — `provider:model` id wala. */
data class AcpModelInfo(
    val modelId: String,
    val name: String,
    val description: String = "",
)

/** ACP mode — edit approval policy ka client ko dikhaya roop. */
data class AcpSessionMode(
    val id: String,
    val name: String,
    val description: String,
)

/** Session ka jawab — models/modes/field_meta (asal _session_response_fields). */
fun buildSessionModelState(models: List<AcpModelInfo>, currentModelId: String): JsonObject =
    buildJsonObject {
        put("availableModels", buildJsonArray {
            for (model in models) {
                add(buildJsonObject {
                    put("modelId", JsonPrimitive(model.modelId))
                    put("name", JsonPrimitive(model.name))
                    if (model.description.isNotEmpty()) put("description", JsonPrimitive(model.description))
                })
            }
        })
        put("currentModelId", JsonPrimitive(currentModelId))
    }

fun buildSessionModeState(currentModeId: String, modes: List<AcpSessionMode>): JsonObject =
    buildJsonObject {
        put("currentModeId", JsonPrimitive(currentModeId))
        put("availableModes", buildJsonArray {
            for (mode in modes) {
                add(buildJsonObject {
                    put("id", JsonPrimitive(mode.id))
                    put("name", JsonPrimitive(mode.name))
                    put("description", JsonPrimitive(mode.description))
                })
            }
        })
    }

/** `{"hermes": {...}}` wala _meta — asal provenance/session meta. */
fun hermesMeta(inner: JsonObject): JsonObject = buildJsonObject {
    put("hermes", inner)
}

/** Kisi JsonElement ko object me badlo, na ho toh khali object. */
fun JsonElement?.asJsonObjectOrEmpty(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())

/** Kisi JsonElement ko string me badlo (string ho toh seedha). */
fun JsonElement?.elementText(): String? {
    if (this == null || this is JsonNull) return null
    if (this is JsonPrimitive) return this.contentOrNull
    return AcpJsonRpc.json.encodeToString(JsonElement.serializer(), this)
}
