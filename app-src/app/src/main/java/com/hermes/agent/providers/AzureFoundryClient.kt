package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Azure Foundry provider profile — asal
 * `plugins/model-providers/azure-foundry/__init__.py` ka Android
 * roop. Asal profile ka base_url jaan-boojh kar khaali hai
 * ("user-supplied base URL") — har Azure deployment ka apna
 * endpoint hota hai, isliye user ko Settings me apna base URL
 * dena hoga; bina uske model list bhi nahi aayegi. `azure` naam
 * is profile ka alias hai (asal bhi yahi hai). Key sirf user ke
 * saved Settings/Keystore se aati hai.
 */
object AzureFoundryProfile : ProviderProfile {
    override val id = "azure-foundry"
    override val displayName = "Azure Foundry"
    override val aliases = setOf("azure", "azure-ai-foundry", "azure-ai")
    override val defaultBaseUrl = ""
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
