package com.hermes.agent.agent

/**
 * Agent loop (dimag) — FINAL_PLAN Kadam 3 me banega.
 *
 * Asal roop: root `run_agent.py` ka AIAgent + `agent/` ka conversation loop
 * (notes/agent §3). Phase-dhancha wahi rahega:
 *   turn context (system prompt + history) banana
 *   → model ko bulana (retry ki neeti ke saath)
 *   → tool round
 *   → compression Tier 1
 *   → finalize (jawab + session save)
 *
 * Pehle sirf OpenAI-compatible (chat_completions) rasta banega;
 * Codex/Anthropic-native raaste BAAD ME hain (FINAL_PLAN §2).
 */
data class ChatMessage(
    val role: String,
    val content: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null
)

data class TurnResult(
    val sessionId: String,
    val finalMessage: ChatMessage?,
    val iterations: Int
)

class HermesAgent {

    /**
     * TODO Kadam 3: asal turn loop yaha aayega. Model/provider chunne ki
     * precedence (request > session > config) hu-ba-hu utregi — yahi woh
     * jaali hai jis se "model apne aap badal gaya" wali shikayat rukegi
     * (notes/gateway §5). Koi provider/model yaha default NAHI rakha jayega.
     */
    suspend fun runConversation(
        sessionId: String,
        userMessage: ChatMessage,
        maxIterations: Int = 15
    ): TurnResult {
        TODO("FINAL_PLAN Kadam 3 — agent loop abhi nahi bana")
    }
}
