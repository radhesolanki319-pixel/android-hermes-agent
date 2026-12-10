package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Native-wire wale teen profiles — asal
 * `plugins/model-providers/anthropic`, `bedrock` aur `vertex`
 * ka Android roop.
 *
 * In teeno ka asal chat call OpenAI-compatible wire par nahi
 * jata: Anthropic ka [AnthropicClient] (messages wire), Bedrock
 * ka [BedrockClient] (Converse wire) aur Vertex ka
 * [VertexClient] (token mint + OpenAI-compatible call) pehle se
 * bane hue hain aur [ApiModeResolver] provider/host dekh kar
 * wahi mode chunta hai. Yaha sirf registry wali pehchan hai —
 * bina iske [com.hermes.agent.agent.ModelSelection] in
 * providers ko "anjaana provider" keh kar rok deta tha.
 * Key/credentials sirf user ke saved Settings/Keystore se
 * aate hain; yaha koi key/default nahi hai.
 */
object AnthropicProfile : ProviderProfile {
    override val id = "anthropic"
    override val displayName = "Anthropic"
    override val aliases = setOf("claude", "claude-oauth", "claude-code")
    override val defaultBaseUrl = "https://api.anthropic.com"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // Messages wire ka apna reasoning andaaz AnthropicClient ke paas hai.
        return ChatExtras()
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        if (url.isBlank()) return null
        return client.fetchModels(url, apiKey)
    }
}

/** AWS Bedrock — asal call [BedrockClient] (Converse wire, SigV4/bearer) karta hai. */
object BedrockProfile : ProviderProfile {
    override val id = "bedrock"
    override val displayName = "AWS Bedrock"
    override val aliases = setOf("aws", "aws-bedrock", "amazon-bedrock", "amazon")
    override val defaultBaseUrl = "https://bedrock-runtime.us-east-1.amazonaws.com"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // Converse wire ka apna reasoning andaaz BedrockClient ke paas hai.
        return ChatExtras()
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        if (url.isBlank()) return null
        return client.fetchModels(url, apiKey)
    }
}

/** Google Vertex AI — asal call [VertexClient] (token mint ke baad OpenAI-compatible wire) karta hai. */
object VertexProfile : ProviderProfile {
    override val id = "vertex"
    override val displayName = "Vertex AI"
    override val aliases = setOf("google-vertex", "vertex-ai", "gcp-vertex", "vertexai")
    override val defaultBaseUrl = "https://aiplatform.googleapis.com"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val topLevel = buildJsonObject {
            if (reasoning != null) {
                val effort = reasoning.effort.trim().lowercase()
                if (!reasoning.enabled || effort == "none") {
                    put("reasoning_effort", "none")
                } else {
                    clampEffort(effort, OPENAI_COMPAT_WIRE_EFFORTS)?.let {
                        put("reasoning_effort", it)
                    }
                }
            }
        }
        return ChatExtras(topLevel = topLevel)
    }

    override suspend fun fetchModels(
        client: OpenAiClient,
        apiKey: String?,
        baseUrl: String
    ): List<String>? {
        val url = baseUrl.ifBlank { defaultBaseUrl }
        if (url.isBlank()) return null
        return client.fetchModels(url, apiKey)
    }
}
