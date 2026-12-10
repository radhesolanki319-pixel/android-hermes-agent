package com.hermes.agent.providers

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Baaki band (bundled) provider profiles — asal
 * `plugins/model-providers/` ke un folders ka Android roop
 * jinke liye alag client file nahi hai. Yeh sab aam
 * OpenAI-compatible (chat_completions) providers hain: asal
 * Hermes me bhi inki pehchan sirf profile darj karna hai aur
 * call aam OpenAI client se jati hai — yaha bhi asal call
 * [OpenAiClient] hi karta hai. Har profile ke id, naam,
 * aliases, base URL aur fallback models asal plugin ke
 * `__init__.py` se hu-ba-hu liye gaye hain. Key sirf user ke
 * saved Settings/Keystore se aati hai; koi key/default
 * provider/model yaha nahi hai.
 */

object AiGatewayProfile : ProviderProfile {
    override val id = "ai-gateway"
    override val displayName = "AI Gateway"
    override val aliases = setOf("vercel", "vercel-ai-gateway", "ai_gateway", "aigateway")
    override val defaultBaseUrl = "https://ai-gateway.vercel.sh/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object AlibabaProfile : ProviderProfile {
    override val id = "alibaba"
    override val displayName = "Alibaba (DashScope)"
    override val aliases = setOf("dashscope", "alibaba-cloud", "qwen-dashscope", "aliyun")
    override val defaultBaseUrl = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object AlibabaCnProfile : ProviderProfile {
    override val id = "alibaba-cn"
    override val displayName = "Alibaba Cloud DashScope (China)"
    override val aliases = setOf("dashscope-cn", "alibaba-cloud-cn")
    override val defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object AlibabaTokenPlanProfile : ProviderProfile {
    override val id = "alibaba-token-plan"
    override val displayName = "Alibaba Cloud (Token Plan)"
    override val aliases = setOf("dashscope-token-plan")
    override val defaultBaseUrl = "https://token-plan.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object AlibabaTokenPlanCnProfile : ProviderProfile {
    override val id = "alibaba-token-plan-cn"
    override val displayName = "Alibaba Cloud (Token Plan, China)"
    override val aliases = setOf("dashscope-token-plan-cn")
    override val defaultBaseUrl = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object AlibabaCodingPlanProfile : ProviderProfile {
    override val id = "alibaba-coding-plan"
    override val displayName = "Alibaba Cloud (Coding Plan)"
    override val aliases = setOf("alibaba_coding", "alibaba-coding", "dashscope-coding")
    override val defaultBaseUrl = "https://coding-intl.dashscope.aliyuncs.com/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object AlibabaCodingPlanCnProfile : ProviderProfile {
    override val id = "alibaba-coding-plan-cn"
    override val displayName = "Alibaba Cloud (Coding Plan, China)"
    override val aliases = setOf("alibaba-coding-cn", "dashscope-coding-cn")
    override val defaultBaseUrl = "https://coding.dashscope.aliyuncs.com/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object CommandCodeProfile : ProviderProfile {
    override val id = "commandcode"
    override val displayName = "CommandCode"
    override val aliases = setOf("commandcode-chat")
    override val defaultBaseUrl = "https://api.commandcode.ai/provider/v1"
    override val fallbackModels = listOf(
        "deepseek/deepseek-v4-pro",
        "deepseek/deepseek-v4-flash",
        "Qwen/Qwen3.7-Max",
        "Qwen/Qwen3.6-Plus",
        "moonshotai/Kimi-K2.6",
        "zai-org/GLM-5.1",
        "MiniMaxAI/MiniMax-M2.7",
        "stepfun/Step-3.5-Flash",
        "xiaomi/mimo-v2.5-pro",
        "google/gemini-3.5-flash",
        "gpt-5.5"
    )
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


/** CommandCode ka Anthropic-wire wala dusra asal profile — extras khaali (messages wire). */
object CommandCodeAnthropicProfile : ProviderProfile {
    override val id = "commandcode-anthropic"
    override val displayName = "CommandCode (Anthropic)"
    override val aliases = setOf("commandcode-claude")
    override val defaultBaseUrl = "https://api.commandcode.ai/provider/v1"
    override val fallbackModels = listOf(
        "claude-sonnet-4-6",
        "claude-opus-4-7",
        "claude-haiku-4-5-20251001"
    )
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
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


object GmiProfile : ProviderProfile {
    override val id = "gmi"
    override val displayName = "GMI Cloud"
    override val aliases = setOf("gmi-cloud", "gmicloud")
    override val defaultBaseUrl = "https://api.gmi-serving.com/v1"
    override val fallbackModels = listOf(
        "zai-org/GLM-5.1-FP8",
        "deepseek-ai/DeepSeek-V3.2",
        "moonshotai/Kimi-K2.5",
        "google/gemini-3.1-flash-lite-preview",
        "anthropic/claude-sonnet-5",
        "anthropic/claude-sonnet-4.6",
        "openai/gpt-5.4"
    )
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object KiloCodeProfile : ProviderProfile {
    override val id = "kilocode"
    override val displayName = "Kilo Code"
    override val aliases = setOf("kilo-code", "kilo", "kilo-gateway")
    override val defaultBaseUrl = "https://api.kilo.ai/api/gateway"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object NebiusProfile : ProviderProfile {
    override val id = "nebius-token-factory"
    override val displayName = "Nebius Token Factory"
    override val aliases = setOf("nebius", "nebius-tokenfactory", "nebius-tf", "token-factory", "tokenfactory")
    override val defaultBaseUrl = "https://api.tokenfactory.nebius.com/v1"
    override val fallbackModels = listOf(
        "Qwen/Qwen3.5-397B-A17B-fast",
        "deepseek-ai/DeepSeek-V4-Pro",
        "zai-org/GLM-5.1",
        "moonshotai/Kimi-K2.5-fast",
        "MiniMaxAI/MiniMax-M2.5-fast",
        "deepseek-ai/DeepSeek-V3.2-fast",
        "NousResearch/Hermes-4-70B",
        "openai/gpt-oss-120b-fast",
        "meta-llama/Llama-3.3-70B-Instruct"
    )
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object NousProfile : ProviderProfile {
    override val id = "nous"
    override val displayName = "Nous Research"
    override val aliases = setOf("nous-portal", "nousresearch")
    override val defaultBaseUrl = "https://inference-api.nousresearch.com/v1"
    override val fallbackModels = listOf(
        "hermes-3-405b",
        "hermes-3-70b"
    )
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


/** Ollama Cloud — asal `OLLAMA_CLOUD_EFFORTS` (minimal par 400 aata hai); xhigh ka override neeche extras me hai. */
object OllamaCloudProfile : ProviderProfile {
    override val id = "ollama-cloud"
    override val displayName = "Ollama Cloud"
    override val aliases = setOf("ollama_cloud")
    override val defaultBaseUrl = "https://ollama.com/v1"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = listOf("none", "low", "medium", "high", "max")

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        val topLevel = buildJsonObject {
            if (reasoning != null) {
                val rawEffort = reasoning.effort.trim().lowercase()
                // Asal OLLAMA_CLOUD_OVERRIDES: xhigh -> max.
                val effort = if (rawEffort == "xhigh") "max" else rawEffort
                if (!reasoning.enabled || effort == "none") {
                    put("reasoning_effort", "none")
                } else {
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object OpenCodeZenProfile : ProviderProfile {
    override val id = "opencode-zen"
    override val displayName = "OpenCode Zen"
    override val aliases = setOf("opencode", "opencode_zen", "zen")
    override val defaultBaseUrl = "https://opencode.ai/zen/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object OpenCodeGoProfile : ProviderProfile {
    override val id = "opencode-go"
    override val displayName = "OpenCode Go"
    override val aliases = setOf("opencode_go", "go", "opencode-go-sub")
    override val defaultBaseUrl = "https://opencode.ai/zen/go/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object StepFunProfile : ProviderProfile {
    override val id = "stepfun"
    override val displayName = "StepFun"
    override val aliases = setOf("step", "stepfun-coding-plan")
    override val defaultBaseUrl = "https://api.stepfun.ai/step_plan/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


object XiaomiProfile : ProviderProfile {
    override val id = "xiaomi"
    override val displayName = "Xiaomi MiMo"
    override val aliases = setOf("mimo", "xiaomi-mimo")
    override val defaultBaseUrl = "https://api.xiaomimimo.com/v1"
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
                    clampEffort(effort, supportedReasoningEfforts)?.let {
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


/** Meta Model API — asal api_mode `codex_responses` hai (Responses wire); extras usi transport ke paas hain, yaha khaali. */
object MetaAiProfile : ProviderProfile {
    override val id = "meta-ai"
    override val displayName = "Meta Model API"
    override val aliases = setOf("meta", "muse", "muse-spark", "model-api", "msl")
    override val defaultBaseUrl = "https://api.meta.ai/v1"
    override val fallbackModels = listOf("muse-spark-1.2")
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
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


/** Ramp Router — asal api_mode `codex_responses`, catalog account-scoped hai isliye fallback khaali; base URL asal host (api.router.com) se. */
object RouterProfile : ProviderProfile {
    override val id = "router"
    override val displayName = "Ramp Router"
    override val aliases = setOf("ramp-router", "ramp", "router.com")
    override val defaultBaseUrl = "https://api.router.com/v1"
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = OPENAI_COMPAT_WIRE_EFFORTS

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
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


/** Tencent TokenHub — asal base_url jaan-boojh kar khaali hai (user-configured); extras asal `tokenhub_effort` se: chunav na ho toh "high", warna low/medium/high par clamp. */
object TencentTokenHubProfile : ProviderProfile {
    override val id = "tencent-tokenhub"
    override val displayName = "Tencent TokenHub"
    override val aliases = emptySet<String>()
    override val defaultBaseUrl = "" // User-configured — asal profile bhi khaali rakhta hai.
    override val fallbackModels = emptyList<String>()
    override val supportedReasoningEfforts = listOf("low", "medium", "high")

    override fun buildChatExtras(
        reasoning: ReasoningConfig?,
        baseUrl: String,
        ollamaNumCtx: Int?
    ): ChatExtras {
        // Asal tokenhub_effort: reasoning na ho toh "high"; warna clamp.
        val effort = if (reasoning == null) {
            "high"
        } else {
            clampEffort(reasoning.effort, supportedReasoningEfforts) ?: "high"
        }
        return ChatExtras(topLevel = buildJsonObject {
            put("reasoning_effort", effort)
        })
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

