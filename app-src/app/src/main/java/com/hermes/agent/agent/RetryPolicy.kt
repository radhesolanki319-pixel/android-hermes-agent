package com.hermes.agent.agent

import com.hermes.agent.providers.OpenAiClientException

/**
 * API call ki retry neeti — FINAL_PLAN Kadam 3.
 *
 * Asal roop: `agent/turn_retry_state.py`, `agent/turn_api_error.py`,
 * `agent/turn_recovery*.py` (notes/agent §2) — har haalat ka alag ilaaj:
 *
 * - 429 (rate-limit) → dobara, badhta hua intezaar (2s, 5s, 10s).
 * - 401 / 403 (auth fail) → turant rukna; dobara karne se kuch nahi
 *   hoga, key galat hai (user ko settings se key badalni hogi).
 * - 400 (bad request) → turant rukna; request hi galat hai.
 * - 5xx (server ki galti) → dobara (2 baar tak).
 * - Network ki gadbad (timeout, connection) → dobara (2 baar tak).
 * - Khaali jawab (koi choice nahi, na text na tool call) → ek baar
 *   dobara, phir rukna (notes/agent §2 — "khali jawab" ka alag ilaaj).
 * - Kata hua jawab (finish_reason == "length") → retry NAHI; turn
 *   aadha lautega, `truncated` nishan ke saath.
 *
 * Faisla data ke roop me hai — loop sirf `decide` poochhta hai.
 */

sealed class RetryDecision {
    /** Itne ms ruk kar dobara koshish karo. */
    data class RetryAfter(val delayMs: Long) : RetryDecision()

    /** Ruk jao — yeh haalat dobara koshish se nahi sudhregi. */
    data class GiveUp(val reason: String) : RetryDecision()
}

object RetryPolicy {
    private val RATE_LIMIT_DELAYS_MS = longArrayOf(2_000, 5_000, 10_000)
    private const val SERVER_ERROR_MAX_ATTEMPTS = 3 // 1 asal + 2 retry
    private const val NETWORK_MAX_ATTEMPTS = 3
    private const val EMPTY_RESPONSE_MAX_ATTEMPTS = 2 // 1 asal + 1 retry

    /**
     * HTTP/network wali galti par faisla. `attempt` 1 se gina jata hai
     * (pehli koshish = 1).
     */
    fun decide(error: Throwable, attempt: Int): RetryDecision {
        val status = (error as? OpenAiClientException)?.statusCode
        return when {
            status == 429 -> {
                val idx = (attempt - 1).coerceIn(0, RATE_LIMIT_DELAYS_MS.lastIndex)
                if (attempt <= RATE_LIMIT_DELAYS_MS.size) {
                    RetryDecision.RetryAfter(RATE_LIMIT_DELAYS_MS[idx])
                } else {
                    RetryDecision.GiveUp("rate-limit: 3 baar dobara karke bhi server ne mana kiya")
                }
            }
            status == 401 || status == 403 ->
                RetryDecision.GiveUp("auth fail (HTTP $status): provider key galat ya khatm — dobara koshish bekaar")
            status == 400 ->
                RetryDecision.GiveUp("bad request (HTTP 400): ${error.message ?: "request galat hai"}")
            status != null && status >= 500 ->
                if (attempt < SERVER_ERROR_MAX_ATTEMPTS) {
                    RetryDecision.RetryAfter(2_000L * attempt)
                } else {
                    RetryDecision.GiveUp("server error (HTTP $status): $SERVER_ERROR_MAX_ATTEMPTS koshishon ke baad bhi nahi chala")
                }
            error is OpenAiClientException ->
                RetryDecision.GiveUp("HTTP ${error.statusCode}: ${error.message ?: ""}")
            else ->
                // Network/timeout (OkHttp IOException aadi) — dobara layak.
                if (attempt < NETWORK_MAX_ATTEMPTS) {
                    RetryDecision.RetryAfter(1_500L * attempt)
                } else {
                    RetryDecision.GiveUp("network fail: $NETWORK_MAX_ATTEMPTS koshishon ke baad bhi server tak baat nahi pahunchee — ${error.message ?: ""}")
                }
        }
    }

    /** Khaali jawab (na text, na tool call) par faisla. */
    fun decideEmptyResponse(attempt: Int): RetryDecision =
        if (attempt < EMPTY_RESPONSE_MAX_ATTEMPTS) {
            RetryDecision.RetryAfter(500)
        } else {
            RetryDecision.GiveUp("khaali jawab: model ne $EMPTY_RESPONSE_MAX_ATTEMPTS baar kuch nahi bheja")
        }
}
