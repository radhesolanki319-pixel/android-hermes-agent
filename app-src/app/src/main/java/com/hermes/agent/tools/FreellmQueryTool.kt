package com.hermes.agent.tools

import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatMessageDto
import com.hermes.agent.providers.FreeLlmApiProfile
import com.hermes.agent.providers.OpenAiClient
import com.hermes.agent.providers.OpenAiClientException
import com.hermes.agent.providers.ProviderConfigStore
import com.hermes.agent.providers.ProviderKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put

/**
 * `freellm_ai_query` tool — FINAL_PLAN Kadam 5 follow-up.
 *
 * Asal roop: `tools/android_tools.py` ka `freellm_ai_query_tool` —
 * FreeLLMAPI ke kisi bhi model se seedha sawal (doosri rai / multi-model
 * reasoning ke liye).
 *
 * ⚠️ ASAL FILE KI GALTI YAHAN NAHI DOHRAYI GAYI: Python code me
 * FreeLLMAPI ki key **hardcode** thi (`FREELLM_API_KEY` ka default
 * value seedha source me). Yaha key kahin likhi nahi hai — woh sirf
 * user ki Settings se aati hai (`ProviderKeyStore`, Android Keystore
 * me encrypt). Key na lagi ho toh tool model ko dikhega hi nahi
 * (`isAvailable`), aur call par saaf galti batayega.
 *
 * Model: asal default `"auto"` tha. Yaha bhi `"auto"` chalega — par
 * uska matlab hai "Settings me chuna hua freellmapi model" (koi
 * default model code me set nahi hai — standing rule). Model seedha
 * naam se bhi diya ja sakta hai (jaise `claude-opus-5`).
 * `max_tokens` asal jaisa 2048 par clamp hota hai.
 */
class FreellmQueryTool(
    private val openAiClient: OpenAiClient,
    private val providerKeyStore: ProviderKeyStore,
    private val providerConfigStore: ProviderConfigStore
) : ToolHandler {

    override val name: String = "freellm_ai_query"
    override val description: String =
        "Synchronously consult a FreeLLM API model for a secondary opinion or multi-model reasoning."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "prompt": {"type": "string", "description": "The prompt or task for the external model."},
            "model": {"type": "string", "description": "Model ID to query (default: 'auto' = the freellmapi model chosen in Settings)."},
            "system_prompt": {"type": "string", "description": "Optional system prompt instructions."},
            "max_tokens": {"type": "integer", "description": "Maximum response tokens (default: 500, max: 2048)."}
          },
          "required": ["prompt"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

    /**
     * Asal `check_fn` wala niyam: key lagi ho tabhi tool dikhe — bina
     * key ke model ise bula hi nahi sakta.
     */
    override fun isAvailable(): Boolean = providerKeyStore.hasApiKey(FreeLlmApiProfile.id)

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val prompt = with(ToolJson) { args.string("prompt") }
            ?: return@withContext ToolJson.error("prompt is required")
        if (prompt.isBlank()) return@withContext ToolJson.error("prompt is required")
        val requestedModel = with(ToolJson) { args.string("model", "auto") }
            ?.trim()?.takeIf { it.isNotBlank() } ?: "auto"
        val systemPrompt = with(ToolJson) { args.string("system_prompt") }
        val maxTokens = (with(ToolJson) { args.int("max_tokens", 500) } ?: 500)
            .coerceIn(1, 2048)
        val apiKey = providerKeyStore.getApiKey(FreeLlmApiProfile.id)
            ?: return@withContext ToolJson.error(
                "FreeLLMAPI key Settings me nahi lagi — Settings me key lagao, phir dobara bulao"
            )
        val model = if (requestedModel == "auto") {
            resolveAutoModel()
                ?: return@withContext ToolJson.error(
                    "model 'auto' ke liye Settings me freellmapi model chuno"
                )
        } else {
            requestedModel
        }
        val baseUrl = providerConfigStore.resolveBaseUrl(FreeLlmApiProfile)
        val messages = buildList {
            systemPrompt?.takeIf { it.isNotBlank() }?.let {
                add(ChatMessageDto(role = "system", content = it))
            }
            add(ChatMessageDto(role = "user", content = prompt))
        }
        val startedAt = System.currentTimeMillis()
        try {
            val response = openAiClient.chatCompletion(
                baseUrl = baseUrl,
                apiKey = apiKey,
                request = ChatCompletionRequest(
                    model = model,
                    messages = messages,
                    maxTokens = maxTokens
                )
            )
            val latencyMs = System.currentTimeMillis() - startedAt
            val answer = response.firstContent()?.trim() ?: ""
            ToolJson.ok {
                put("model", model)
                put("latency_ms", latencyMs)
                put("answer", answer)
            }
        } catch (e: OpenAiClientException) {
            val latencyMs = System.currentTimeMillis() - startedAt
            ToolJson.error(
                "FreeLLM query fail (HTTP ${e.statusCode}, ${latencyMs}ms): ${e.message ?: "anjaan galti"}"
            )
        } catch (e: Exception) {
            val latencyMs = System.currentTimeMillis() - startedAt
            ToolJson.error(
                "FreeLLM query fail (${latencyMs}ms): ${e.message ?: e::class.simpleName}"
            )
        }
    }

    /**
     * `"auto"` = Settings me chuna hua model, sirf tab jab chuna hua
     * provider freellmapi ho. Koi default model yaha set nahi hota.
     */
    private fun resolveAutoModel(): String? {
        if (providerConfigStore.getSelectedProviderId()?.trim()?.lowercase() !=
            FreeLlmApiProfile.id
        ) {
            return null
        }
        return providerConfigStore.getSelectedModel()?.trim()?.takeIf { it.isNotBlank() }
    }
}
