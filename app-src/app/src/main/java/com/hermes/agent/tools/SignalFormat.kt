package com.hermes.agent.tools

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Signal format + rate-limit scheduler — PARITY_LIST §6a (`send_message` ke liye).
 *
 * Asal roop: `gateway/platforms/signal_format.py`
 * (`markdown_to_signal` + helpers), `gateway/platforms/signal_rate_limit.py`
 * (token-bucket scheduler + constants) aur `agent/retry_utils.py` ka
 * `parse_retry_after_seconds` (numeric/string roop).
 *
 * Android roop ke niyam (pakka):
 * - Python string positions code points hain; Kotlin ke regex UTF-16
 *   offsets dete hain — saari positions yaha code-point offsets me
 *   hain (`offsetByCodePoints` se badli jati hain), taaki astral chars
 *   (emoji) par bhi ranges asal jaisi rahein.
 * - Signal styles `bodyRanges` hain — `start:length:STYLE`, positions
 *   UTF-16 code units me (asal `_utf16_len` jaisa).
 * - Scheduler process-wide token bucket hai (capacity 50, refill
 *   1 token / 4s default); `acquire` tokens kaat-ta NAHI — bucket
 *   server capacity ka model hai; `reportRpcDuration` RPC ke baad
 *   kaat-ta hai; 429 par `feedback` bucket khaali kar ke refill
 *   rate dobara calibrate karta hai. Coroutines (`Mutex` + `delay`)
 *   se — asal `asyncio.Lock` + `asyncio.sleep` ka roop.
 * - `_format_wait` wahi labels deta hai jo `locales/en.yaml` me hain
 *   (`"{count}s"` / `"{count} min"`).
 */

/** Asal `SIGNAL_MAX_ATTACHMENTS_PER_MSG` — ek sandesh me zyada se zyada attachments. */
const val SIGNAL_MAX_ATTACHMENTS_PER_MSG: Int = 32

/** Asal `SIGNAL_RATE_LIMIT_BUCKET_CAPACITY` — server token bucket capacity. */
const val SIGNAL_RATE_LIMIT_BUCKET_CAPACITY: Double = 50.0

/** Asal `SIGNAL_RATE_LIMIT_DEFAULT_RETRY_AFTER` — default token refill interval. */
const val SIGNAL_RATE_LIMIT_DEFAULT_RETRY_AFTER: Double = 4.0

/** Asal `SIGNAL_RATE_LIMIT_MAX_ATTEMPTS` — pehli koshish + 1 retry. */
const val SIGNAL_RATE_LIMIT_MAX_ATTEMPTS: Int = 2

/** Asal `SIGNAL_BATCH_PACING_NOTICE_THRESHOLD` — isse zyada wait ho toh user ko suchna. */
const val SIGNAL_BATCH_PACING_NOTICE_THRESHOLD: Double = 10.0

/** Asal `SIGNAL_RPC_ERROR_RATELIMIT` — signal-cli (v0.14.3+) JSON-RPC rate-limit code. */
const val SIGNAL_RPC_ERROR_RATELIMIT: Int = -5

/** Asal `MAX_MESSAGE_LENGTH` (`gateway/platforms/signal.py`) — Signal sandesh size limit. */
const val SIGNAL_MAX_MESSAGE_LENGTH: Int = 8000

private val RETRY_AFTER_RE = Regex("Retry after (\\d+(?:\\.\\d+)?)\\s*second", RegexOption.IGNORE_CASE)

/**
 * Asal `parse_retry_after_seconds` (numeric/string roop) — `Retry-After`
 * value (number / number-string / HTTP-date / headers map) → seconds
 * (0.0 par clamp); na mile / na parse ho toh null.
 */
fun parseRetryAfterSeconds(valueOrHeaders: Any?): Double? {
    var raw: Any? = valueOrHeaders
    if (raw != null && raw !is String && raw !is Number && raw !is Boolean) {
        if (raw is Map<*, *>) {
            raw = raw["Retry-After"] ?: raw["retry-after"]
        } else {
            return null
        }
    }
    if (raw == null || raw is Boolean) return null
    if (raw is Number) return max(0.0, raw.toDouble())
    val text = raw.toString().trim()
    text.toDoubleOrNull()?.let { return max(0.0, it) }
    // HTTP-date roop (RFC 1123) — ab se kitne seconds baad hai.
    return try {
        val date = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US))
        max(0.0, (date.toEpochSecond() - System.currentTimeMillis() / 1000).toDouble())
    } catch (e: Exception) {
        null
    }
}

private fun errorMessage(err: Any?): String =
    if (err is Map<*, *>) (err["message"]?.toString() ?: "") else err.toString()

/**
 * Asal `_extract_retry_after_seconds` — signal-cli rate-limit error se
 * per-token Retry-After: pehle `error.data.response.results[*].retryAfterSeconds`
 * (signal-cli ≥ v0.14.3), phir "Retry after N seconds" sandesh se.
 */
fun extractRetryAfterSeconds(err: Any?): Double? {
    if (err is Map<*, *>) {
        val data = err["data"] as? Map<*, *>
        val response = data?.get("response") as? Map<*, *>
        val results = response?.get("results") as? List<*>
        val candidates = (results ?: emptyList<Any?>()).mapNotNull { r ->
            if (r is Map<*, *>) parseRetryAfterSeconds(r["retryAfterSeconds"]) else null
        }
        if (candidates.isNotEmpty()) return candidates.maxOrNull()
    }
    val match = RETRY_AFTER_RE.find(errorMessage(err))
    return if (match != null) parseRetryAfterSeconds(match.groupValues[1]) else null
}

/** Asal `_is_signal_rate_limit_error` — signal-cli RPC error rate-limit hai ya nahi. */
fun isSignalRateLimitError(err: Any?): Boolean {
    if (err is Map<*, *> && err["code"] == SIGNAL_RPC_ERROR_RATELIMIT) return true
    val message = errorMessage(err)
    val lower = message.lowercase()
    return "[429]" in message || "ratelimit" in lower || "retrylaterexception" in lower || "retry after" in lower
}

/** Asal `_format_wait` — user ko dikhane wala wait label (`"{count}s"` / `"{count} min"`). */
fun formatSignalWait(seconds: Double): String {
    val s = max(0.0, seconds)
    return if (s < 90) "${s.toLong()}s" else "${max(1, (s / 60).toLong())} min"
}

/** Asal `_signal_send_timeout` — attachments serially upload hote hain: 5s/attachment, 60s floor. */
fun signalSendTimeout(numAttachments: Int): Double =
    if (numAttachments <= 0) 30.0 else max(60.0, 5.0 * numAttachments)

/**
 * Asal `SignalAttachmentScheduler` — process-wide token-bucket simulator.
 * `nowMs` seam jaanch ke liye hai (asal `time.monotonic()`).
 */
class SignalAttachmentScheduler(
    val capacity: Double = SIGNAL_RATE_LIMIT_BUCKET_CAPACITY,
    defaultRetryAfter: Double = SIGNAL_RATE_LIMIT_DEFAULT_RETRY_AFTER
) {
    var tokens: Double = capacity
        private set
    var refillRate: Double = 1.0 / defaultRetryAfter
        private set
    private var lastRefillMs: Long = System.nanoTime() / 1_000_000
    private val lock = Mutex()

    /** Asal `_projected_tokens` — `now` par bucket me kitne tokens hote, bina state badle. */
    fun projectedTokens(nowMs: Long = System.nanoTime() / 1_000_000): Double {
        val elapsedSec = (nowMs - lastRefillMs) / 1000.0
        return if (elapsedSec > 0 && tokens < capacity) min(capacity, tokens + elapsedSec * refillRate) else tokens
    }

    private fun refill(nowMs: Long = System.nanoTime() / 1_000_000) {
        tokens = projectedTokens(nowMs)
        lastRefillMs = nowMs
    }

    /** Asal `estimate_wait` — `n` tokens kab milenge (lock-free, sirf suchna ke liye). */
    fun estimateWait(n: Int): Double {
        val deficit = n - projectedTokens()
        return if (deficit <= 0) 0.0 else deficit / refillRate
    }

    /**
     * Asal `acquire` — kam se kam `n` tokens milne tak ruko; sote hue
     * seconds lautata hai. Tokens kaat-ta NAHI — RPC ke baad
     * [reportRpcDuration] se sync hota hai.
     */
    suspend fun acquire(n: Int): Double {
        if (n <= 0) return 0.0
        if (n > capacity) throw SignalSchedulerError("Signal scheduler was called requesting $n tokens (max is $capacity)")
        var totalSlept = 0.0
        var firstPass = true
        while (true) {
            val wait: Double
            lock.withLock {
                refill()
                if (tokens >= n) return totalSlept
                wait = (n - tokens) / refillRate
            }
            firstPass = false
            kotlinx.coroutines.delay((wait * 1000).toLong())
            totalSlept += wait
        }
    }

    /** Asal `report_rpc_duration` — poore hue send RPC ke liye `n` tokens kaato (upload window ka refill credit nahi). */
    suspend fun reportRpcDuration(rpcDurationSec: Double, nAttachments: Int) {
        if (nAttachments <= 0) return
        lock.withLock {
            tokens = max(0.0, tokens - nAttachments.toDouble())
            lastRefillMs = System.nanoTime() / 1_000_000
        }
    }

    /** Asal `feedback` — 429 ke baad: bucket khaali + retry_after se refill rate dobara calibrate. */
    fun feedback(retryAfter: Double?, nAttempted: Int) {
        if (retryAfter != null && retryAfter > 0) {
            val newRate = 1.0 / retryAfter
            if (newRate != refillRate) refillRate = newRate
        }
        tokens = 0.0
        lastRefillMs = System.nanoTime() / 1_000_000
    }

    /** Asal `state` — diagnostic logging ke liye (read-only). */
    fun state(): Map<String, Any> = mapOf(
        "tokens" to ((projectedTokens() * 10).toLong() / 10.0),
        "capacity" to capacity.toInt(),
        "refill_rate" to ((refillRate * 10000).toLong() / 10000.0),
        "refill_seconds_per_token" to if (refillRate > 0) ((1.0 / refillRate * 10).toLong() / 10.0) else Double.POSITIVE_INFINITY
    )
}

/** Asal `SignalSchedulerError`. */
class SignalSchedulerError(message: String) : Exception(message)

/** Asal `SignalRateLimitError` — `retry_after` server ka per-token Retry-After hai. */
class SignalRateLimitError(message: String, val retryAfter: Double? = null) : Exception(message)

/** Process-wide scheduler — asal `get_scheduler()` (pehli baar banta hai). */
object SignalSchedulerHolder {
    @Volatile
    private var scheduler: SignalAttachmentScheduler? = null

    fun get(): SignalAttachmentScheduler {
        return scheduler ?: synchronized(this) {
            scheduler ?: SignalAttachmentScheduler().also { scheduler = it }
        }
    }

    /** Test-only — asal `_reset_scheduler()`. */
    fun reset() {
        synchronized(this) { scheduler = null }
    }
}

// ---------------------------------------------------------------------------
// markdown_to_signal
// ---------------------------------------------------------------------------

private val SIGNAL_CODE_BLOCK_RE = Regex("```[a-zA-Z0-9_+-]*\n?(.*?)```", RegexOption.DOT_MATCHES_ALL)
private val SIGNAL_HEADING_RE = Regex("^#{1,6}\\s+", RegexOption.MULTILINE)
private val SIGNAL_INLINE_PATTERNS: List<Pair<Regex, String>> = listOf(
    Regex("\\*\\*(.+?)\\*\\*", RegexOption.DOT_MATCHES_ALL) to "BOLD",
    Regex("__(.+?)__", RegexOption.DOT_MATCHES_ALL) to "BOLD",
    Regex("~~(.+?)~~", RegexOption.DOT_MATCHES_ALL) to "STRIKETHROUGH",
    Regex("`(.+?)`") to "MONOSPACE",
    Regex("(?<!\\*)\\*(?!\\*| )(.+?)(?<!\\*)\\*(?!\\*)") to "ITALIC",
    Regex("(?<!\\w)_(?!_)(.+?)(?<!_)_(?!\\w)") to "ITALIC"
)

private fun cpIndex(text: String, utf16Index: Int): Int = text.codePointCount(0, utf16Index.coerceIn(0, text.length))
private fun utf16Index(text: String, cpIndex: Int): Int =
    text.offsetByCodePoints(0, cpIndex.coerceIn(0, text.codePointCount(0, text.length)))

private fun cpSubstring(text: String, startCp: Int, endCp: Int = text.codePointCount(0, text.length)): String {
    val s = utf16Index(text, startCp)
    val e = utf16Index(text, endCp.coerceAtMost(text.codePointCount(0, text.length)))
    return text.substring(s, e)
}

/** Asal `_normalize_bullet_markers` — Markdown bullets → plain `•` (fenced code byte-for-byte bachta hai). */
fun normalizeSignalBulletMarkers(source: String): String {
    val parts = splitKeepingCodeFences(source)
    return parts.mapIndexed { idx, part ->
        if (idx % 2 == 0) {
            Regex("(?m)^([ \\t]{0,3})[-*+]\\s+").replace(part) { "${it.groupValues[1]}• " }
        } else part
    }.joinToString("")
}

/** `re.split(r"(```.*?```)", source, DOTALL)` ka roop — odd indices code fences hain. */
fun splitKeepingCodeFences(source: String): List<String> {
    val fenceRe = Regex("```.*?```", RegexOption.DOT_MATCHES_ALL)
    val parts = mutableListOf<String>()
    var cursor = 0
    for (m in fenceRe.findAll(source)) {
        parts.add(source.substring(cursor, m.range.first))
        parts.add(m.value)
        cursor = m.range.last + 1
    }
    parts.add(source.substring(cursor))
    return parts
}

/** Asal `_fence_tables` — har GFM table ko fence me lapeto (code-block pass use MONOSPACE range banata hai). */
fun fenceSignalTables(source: String): String {
    val parts = splitKeepingCodeFences(source)
    return parts.mapIndexed { idx, part -> if (idx % 2 == 1) part else fenceUnfencedSignalTables(part) }
        .joinToString("")
}

/** Asal `_fence_unfenced_tables` — fence ke bahar wali tables ko align kar ke fence me lapeto. */
fun fenceUnfencedSignalTables(text: String): String {
    if ('|' !in text) return text
    val lines = text.split("\n")
    val out = mutableListOf<String>()
    var i = 0
    val n = lines.size
    while (i < n) {
        if ('|' in lines[i] && i + 1 < n && isTableDivider(lines[i + 1])) {
            var j = i + 2
            while (j < n && '|' in lines[j] && lines[j].trim().isNotEmpty()) j++
            out.add("```")
            out.add(realignMarkdownTables(lines.subList(i, j).joinToString("\n"), 40))
            out.add("```")
            i = j
            continue
        }
        out.add(lines[i])
        i++
    }
    return out.joinToString("\n")
}

/**
 * Asal `markdown_to_signal` — markdown → plain text + Signal textStyles
 * list (`"start:length:STYLE"`, positions UTF-16 units me).
 * Styles: BOLD, ITALIC, STRIKETHROUGH, MONOSPACE.
 */
fun markdownToSignal(text: String): Pair<String, List<String>> {
    var working = fenceSignalTables(normalizeSignalBulletMarkers(Regex("\\n{3,}").replace(text, "\n\n").trim()))
    val styles = mutableListOf<Triple<Int, Int, String>>() // (code-point start, length, style)
    // Code blocks: andar ka text nikaalo, MONOSPACE range darj karo.
    while (true) {
        val match = SIGNAL_CODE_BLOCK_RE.find(working) ?: break
        val inner = match.groupValues[1].trimEnd('\n')
        val startCp = cpIndex(working, match.range.first)
        styles.add(Triple(startCp, inner.codePointCount(0, inner.length), "MONOSPACE"))
        working = working.substring(0, match.range.first) + inner + working.substring(match.range.last + 1)
    }
    // Headings: marker hatakar BOLD range darj karo.
    var newText = ""
    var lastEndCp = 0
    for (match in SIGNAL_HEADING_RE.findAll(working)) {
        val matchStartCp = cpIndex(working, match.range.first)
        val matchEndCp = cpIndex(working, match.range.last + 1)
        newText += cpSubstring(working, lastEndCp, matchStartCp)
        val textAfter = cpSubstring(working, matchEndCp)
        val eolRel = textAfter.indexOf("\n")
        val eolCp = if (eolRel == -1) working.codePointCount(0, working.length) else matchEndCp + cpIndex(textAfter, eolRel)
        val headingText = cpSubstring(working, matchEndCp, eolCp)
        styles.add(Triple(newText.codePointCount(0, newText.length), headingText.codePointCount(0, headingText.length), "BOLD"))
        newText += headingText
        lastEndCp = eolCp
    }
    working = newText + cpSubstring(working, lastEndCp)
    // Inline markers: pehle claim karne wala pattern jeetta hai; overlap wale baad wale girte hain.
    data class InlineMatch(val ms: Int, val me: Int, val g1s: Int, val g1e: Int, val style: String)
    val allMatches = mutableListOf<InlineMatch>()
    val occupied = mutableListOf<Pair<Int, Int>>()
    for ((pattern, style) in SIGNAL_INLINE_PATTERNS) {
        for (match in pattern.findAll(working)) {
            val ms = cpIndex(working, match.range.first)
            val me = cpIndex(working, match.range.last + 1)
            if (occupied.none { (os, oe) -> ms < oe && me > os }) {
                val g1 = match.groups[1] ?: continue
                allMatches.add(
                    InlineMatch(ms, me, cpIndex(working, g1.range.first), cpIndex(working, g1.range.last + 1), style)
                )
                occupied.add(ms to me)
            }
        }
    }
    allMatches.sortWith(compareBy({ it.ms }, { it.me }, { it.g1s }, { it.g1e }, { it.style }))
    // Markers hatakar, pehle wale block/heading ranges ko shift karo.
    var result = ""
    lastEndCp = 0
    val removals = mutableListOf<Pair<Int, Int>>()
    val inlineStyles = mutableListOf<Triple<Int, Int, String>>()
    for ((ms, me, g1s, g1e, style) in allMatches) {
        if (g1s > ms) removals.add(ms to g1s - ms)
        if (me > g1e) removals.add(g1e to me - g1e)
        result += cpSubstring(working, lastEndCp, ms)
        val inner = cpSubstring(working, g1s, g1e)
        inlineStyles.add(Triple(result.codePointCount(0, result.length), inner.codePointCount(0, inner.length), style))
        result += inner
        lastEndCp = me
    }
    removals.sortBy { it.first }
    fun adjust(pos: Int): Int {
        var shift = 0
        for ((removePos, removeLen) in removals) {
            if (removePos >= pos) break
            shift += min(removeLen, pos - removePos)
        }
        return pos - shift
    }
    val adjustedPrior = styles.mapNotNull { (start, length, style) ->
        val adjStart = adjust(start)
        val adjLen = adjust(start + length) - adjStart
        if (adjStart + adjLen > adjStart) Triple(adjStart, adjLen, style) else null
    }
    working = result + cpSubstring(working, lastEndCp)
    val totalCp = working.codePointCount(0, working.length)
    val styleStrings = mutableListOf<String>()
    for ((cpStart, cpLen, styleType) in (adjustedPrior + inlineStyles).sortedWith(
        compareBy({ it.first }, { it.second }, { it.third })
    )) {
        if (cpStart in 0..totalCp && cpStart + cpLen <= totalCp) {
            val u16Start = utf16Len(cpSubstring(working, 0, cpStart))
            val u16Len = utf16Len(cpSubstring(working, cpStart, cpStart + cpLen))
            styleStrings.add("$u16Start:$u16Len:$styleType")
        }
    }
    return working to styleStrings
}
