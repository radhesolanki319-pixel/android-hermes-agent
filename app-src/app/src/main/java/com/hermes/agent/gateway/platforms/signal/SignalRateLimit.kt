package com.hermes.agent.gateway.platforms.signal

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlin.math.roundToInt

// Signal attachment rate-limit scheduler — asal
// `gateway/platforms/signal_rate_limit.py` ka Android roop.
//
// Signal server attachment ke liye token-bucket lagata hai:
// capacity 50 token, refill ~1 token / 4s. Yeh scheduler uska
// process-wide model hai — `acquire(n)` bhejne se pehle token ka
// intezaar karta hai; 429 par `feedback(retry_after, n)` se
// server ke hint se refill rate calibrate hoti hai. Token sirf
// validated success par katte hain (`reportRpcDuration`) — server
// ne accept hi nahi kiya toh kuch nahi kata.

// Asal `SIGNAL_MAX_ATTACHMENTS_PER_MSG` — ek message me max 32 attachments.
const val SIGNAL_MAX_ATTACHMENTS_PER_MSG = 32

// Asal `SIGNAL_RATE_LIMIT_BUCKET_CAPACITY` — server bucket, 50 token.
const val SIGNAL_RATE_LIMIT_BUCKET_CAPACITY = 50

// Asal `SIGNAL_RATE_LIMIT_DEFAULT_RETRY_AFTER` — default refill, 1 token / 4s.
const val SIGNAL_RATE_LIMIT_DEFAULT_RETRY_AFTER_SECONDS = 4.0

// Asal `SIGNAL_RATE_LIMIT_MAX_ATTEMPTS` — pehla try + 1 retry.
const val SIGNAL_RATE_LIMIT_MAX_ATTEMPTS = 2

// Asal `SIGNAL_BATCH_PACING_NOTICE_THRESHOLD` — isse zyada wait ho toh user ko khabar, 10s.
const val SIGNAL_BATCH_PACING_NOTICE_THRESHOLD_SECONDS = 10.0

// Asal `SIGNAL_RPC_ERROR_RATELIMIT` — signal-cli (v0.14.3+) JSON-RPC error code.
const val SIGNAL_RPC_ERROR_RATELIMIT = -5

/** Asal `SignalRateLimitError` — 429 / RateLimitException. `retryAfter` server ka per-token hint (seconds) ya null. */
class SignalRateLimitError(message: String, val retryAfter: Double? = null) : Exception(message)

/** Asal `SignalSchedulerError` — capacity se zyada token manga gaya. */
class SignalSchedulerError(message: String) : Exception(message)

private val RETRY_AFTER_RE = Regex("Retry after (\\d+(?:\\.\\d+)?)\\s*second", RegexOption.IGNORE_CASE)

/**
 * Asal `parse_retry_after_seconds` (agent/retry_utils.py) ka chhota
 * roop — number ya numeric string ya HTTP-date; na mile toh null.
 */
fun parseRetryAfterSeconds(value: Any?): Double? {
    when (value) {
        null -> return null
        is Number -> return max(0.0, value.toDouble())
        is String -> {
            val text = value.trim()
            if (text.isEmpty()) return null
            text.toDoubleOrNull()?.let { return max(0.0, it) }
            // HTTP-date form (RFC 7231): us pal tak ke seconds, 0 par clamp.
            return try {
                val whenInstant = Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(text))
                max(0.0, (whenInstant.toEpochMilli() - System.currentTimeMillis()) / 1000.0)
            } catch (e: Exception) {
                null
            }
        }
        else -> return null
    }
}

private fun signalErrorMessage(err: JsonElement?): String {
    val obj = err as? JsonObject ?: return err?.toString().orEmpty()
    return obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
}

/**
 * Asal `_extract_retry_after_seconds` — pehle
 * `error.data.response.results[*].retryAfterSeconds` (max), phir
 * message me "Retry after N seconds" (RetryLaterException).
 */
fun extractRetryAfterSeconds(err: JsonElement?): Double? {
    val obj = err as? JsonObject
    if (obj != null) {
        val results = obj["data"]?.jsonObject?.get("response")?.jsonObject?.get("results")?.jsonArray
        val candidates = results?.mapNotNull { r ->
            val retry = (r as? JsonObject)?.get("retryAfterSeconds")
            val num = retry?.jsonPrimitive?.doubleOrNull
            if (num != null) parseRetryAfterSeconds(num) else null
        }?.filterNotNull().orEmpty()
        if (candidates.isNotEmpty()) return candidates.max()
    }
    val match = RETRY_AFTER_RE.find(signalErrorMessage(err)) ?: return null
    return parseRetryAfterSeconds(match.groupValues[1])
}

/**
 * Asal `_is_signal_rate_limit_error` — typed `RATELIMIT_ERROR`
 * code (v0.14.3+), legacy `[429]` / `RateLimitException`, ya
 * libsignal-net ka `RetryLaterException` / "Retry after N seconds".
 */
fun isSignalRateLimitError(err: JsonElement?): Boolean {
    val obj = err as? JsonObject
    if (obj != null && obj["code"]?.jsonPrimitive?.intOrNull == SIGNAL_RPC_ERROR_RATELIMIT) return true
    val message = signalErrorMessage(err)
    val lower = message.lowercase()
    return "[429]" in message ||
        "ratelimit" in lower || "retrylaterexception" in lower || "retry after" in lower
}

/**
 * Asal `_format_wait` — user ko dikhane wala wait label (asal i18n
 * ki jagah saada Hinglish: "42 second" / "3 minute").
 */
fun formatSignalWait(seconds: Double): String {
    val s = max(0.0, seconds)
    return if (s < 90) "${s.roundToInt()} second" else "${max(1, (s / 60).roundToInt())} minute"
}

/**
 * Asal `_signal_send_timeout` — signal-cli attachments serially
 * upload karta hai, isliye 5s/attachment, 60s floor (default 30s
 * bade batch ko beech me kaat deta tha).
 */
fun signalSendTimeoutSeconds(numAttachments: Int): Double =
    if (numAttachments <= 0) 30.0 else max(60.0, 5.0 * numAttachments)

/**
 * Asal `SignalAttachmentScheduler` — token-bucket simulator.
 * `acquire(n)` tab tak rukta hai jab tak `n` token na hon; token
 * katte NAHI — `reportRpcDuration` success ke baad kat-ta hai.
 * Lock sleep ke dauraan chhoda jata hai (dusre caller beech me
 * aate hain); har sleep ke baad dobara check hota hai.
 */
class SignalAttachmentScheduler(
    val capacity: Double = SIGNAL_RATE_LIMIT_BUCKET_CAPACITY.toDouble(),
    defaultRetryAfter: Double = SIGNAL_RATE_LIMIT_DEFAULT_RETRY_AFTER_SECONDS
) {
    @Volatile var tokens: Double = capacity
        private set
    @Volatile var refillRate: Double = 1.0 / defaultRetryAfter
        private set
    private var lastRefillMonoSeconds: Double = monotonicSeconds()
    private val lock = Mutex()

    private fun monotonicSeconds(): Double = System.nanoTime() / 1_000_000_000.0

    /** Asal `_projected_tokens` — state badle bina `now` par kitne token hote. */
    fun projectedTokens(now: Double? = null): Double {
        val at = now ?: monotonicSeconds()
        val elapsed = at - lastRefillMonoSeconds
        if (elapsed > 0 && tokens < capacity) return minOf(capacity, tokens + elapsed * refillRate)
        return tokens
    }

    private fun refill() {
        val now = monotonicSeconds()
        tokens = projectedTokens(now)
        lastRefillMonoSeconds = now
    }

    /** Asal `estimate_wait` — `n` token milne tak ke seconds (lock-free, sirf notice ke liye). */
    fun estimateWait(n: Int): Double {
        val deficit = n - projectedTokens()
        return if (deficit <= 0) 0.0 else deficit / refillRate
    }

    /** Asal `acquire` — `n` token milne tak ruko; soye hue seconds wapas. */
    suspend fun acquire(n: Int): Double {
        if (n <= 0) return 0.0
        if (n > capacity) {
            throw SignalSchedulerError("Signal scheduler was called requesting $n tokens (max is ${capacity.toInt()})")
        }
        var totalSlept = 0.0
        var firstPass = true
        while (true) {
            val wait: Double
            lock.withLock {
                refill()
                if (tokens >= n) return totalSlept
                wait = (n - tokens) / refillRate
            }
            if (firstPass) {
                Log.i(
                    "SignalScheduler",
                    "Signal scheduler: pausing ${"%.1f".format(wait)}s for $n tokens " +
                        "(refill=${"%.4f".format(refillRate)}/s)"
                )
                firstPass = false
            }
            delay((wait * 1000).toLong())
            totalSlept += wait
        }
    }

    /**
     * Asal `report_rpc_duration` — safal send RPC ke baad `n`
     * token kato. Upload window ka refill credit NAHI milta
     * (server RPC start par bucket check karta hai, response ke
     * baad hi refill shuru karta hai — credit dene se drift
     * jama hokar 429 aate hain).
     */
    suspend fun reportRpcDuration(rpcDuration: Double, nAttachments: Int) {
        if (nAttachments <= 0) return
        lock.withLock {
            tokens = max(0.0, tokens - nAttachments.toDouble())
            lastRefillMonoSeconds = monotonicSeconds()
        }
    }

    /**
     * Asal `feedback` — 429 ke baad: bucket khaali karo, aur
     * `retryAfter` (per-token window) ho toh refill rate calibrate karo.
     */
    fun feedback(retryAfter: Double?, nAttempted: Int) {
        if (retryAfter != null && retryAfter > 0) {
            val newRate = 1.0 / retryAfter
            if (newRate != refillRate) {
                Log.i(
                    "SignalScheduler",
                    "Signal scheduler: calibrating refill_rate to ${"%.4f".format(newRate)} " +
                        "tokens/sec (server retry_after=${"%.1f".format(retryAfter)}s per token)"
                )
                refillRate = newRate
            }
        }
        tokens = 0.0
        lastRefillMonoSeconds = monotonicSeconds()
    }

    /** Asal `state()` — diagnostic snapshot (read-only). */
    fun state(): Map<String, Any> = mapOf(
        "tokens" to ((projectedTokens() * 10).roundToInt() / 10.0),
        "capacity" to capacity.toInt(),
        "refill_rate" to ((refillRate * 10000).roundToInt() / 10000.0),
        "refill_seconds_per_token" to if (refillRate > 0) ((1.0 / refillRate * 10).roundToInt() / 10.0) else Double.POSITIVE_INFINITY
    )
}

@Volatile
private var sharedSignalScheduler: SignalAttachmentScheduler? = null

/** Asal `get_scheduler()` — process-wide scheduler (pehli baar banta hai). */
fun getSignalScheduler(): SignalAttachmentScheduler {
    return sharedSignalScheduler ?: synchronized(SignalRateLimitKtLock) {
        sharedSignalScheduler ?: SignalAttachmentScheduler().also { sharedSignalScheduler = it }
    }
}

private object SignalRateLimitKtLock

/** Asal `_reset_scheduler()` — test-only: cached scheduler hatao. */
fun resetSignalSchedulerForTest() {
    synchronized(SignalRateLimitKtLock) { sharedSignalScheduler = null }
}
