package com.hermes.agent.tools

import com.hermes.agent.providers.FunctionDefinitionDto
import com.hermes.agent.providers.ToolDefinitionDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Tool registry — FINAL_PLAN Kadam 5 me banega.
 *
 * Asal roop: `tools/registry.py` + `model_tools.py` + `toolsets.py`
 * (notes/tools §3). Har tool ka wohi khayal rahega: naam + JSON schema +
 * handler + uplabdhata-jaanch (check_fn), aur toolset wali chhaant.
 *
 * ⭐ FINAL_PLAN §2 ki sudhaar: dispatch LOCAL handler chalata hai —
 * OkHttp se nahi. OkHttp sirf un tools ke ANDAR lagega jo khud network
 * par jate hain.
 *
 * Android wale tools (Kadam 5) seedhe APIs se banege: torch →
 * CameraManager (PowerManager NAHI — FINAL_PLAN §3a), battery →
 * BatteryManager, clipboard → ClipboardManager, vibrate → Vibrator.
 * 7va tool (android_display) NAHI banega (FINAL_PLAN §3d).
 */
interface ToolHandler {
    /** Model ko dikhne wala naam. */
    val name: String

    /** Model ko dikhane wala chhota bayan (na ho toh khaali). */
    val description: String
        get() = ""

    /** Tool ke arguments ka JSON schema (model ko bhejne ke liye). */
    val schemaJson: String

    /** Phone par yeh tool asal me uplabdh hai ya nahi (asal check_fn). */
    fun isAvailable(): Boolean

    /** Asal kaam — local chalega. Args JSON string me aayenge. */
    suspend fun execute(argsJson: String): String
}

class ToolRegistry {
    private val tools = LinkedHashMap<String, ToolHandler>()

    // TODO Kadam 5: toolset wali chhaant aur ApprovalGate ka mel yaha aayega.
    fun register(tool: ToolHandler) {
        tools[tool.name] = tool
    }

    fun find(name: String): ToolHandler? = tools[name]

    fun available(): List<ToolHandler> = tools.values.filter { it.isAvailable() }

    /**
     * Model ko bhejne wale tool definitions (OpenAI function-calling
     * roop) — Kadam 3 ka agent loop yahi bhejta hai. Khaali ho toh
     * khaali list (loop phir `tools` field hi nahi bhejta).
     */
    fun definitions(): List<ToolDefinitionDto> = available().map { handler ->
        val params = try {
            Json.Default.parseToJsonElement(handler.schemaJson).jsonObject
        } catch (e: Exception) {
            null
        }
        ToolDefinitionDto(
            function = FunctionDefinitionDto(
                name = handler.name,
                description = handler.description.takeIf { it.isNotBlank() },
                parameters = params
            )
        )
    }
}
