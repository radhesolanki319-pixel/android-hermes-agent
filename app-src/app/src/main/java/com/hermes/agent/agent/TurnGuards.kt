package com.hermes.agent.agent

import com.hermes.agent.providers.OpenAiClientException
import com.hermes.agent.providers.UsageDto
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Turn ke "chhote rakshak" — §1 PARITY_LIST wala hissa.
 *
 * Asal roop (asal Hermes, `agent/`):
 * - `repetition_guard.py` — repetition loop pakadna
 * - `empty_response_guard.py` — khaali jawab par deterministic pehchan + retry budget
 * - `think_scrubber.py` — reasoning/thinking blocks ko stream se saaf karna
 * - `error_classifier.py` — API galti ko wajah + ilaaj ke hisaab se baantna
 *
 * Yeh chaaro yaha ek hi file me hain, kyunki chaaro ka kaam ek hi hai:
 * model ke jawab ko turn me ghusne se PEHLE jaanchna. Har rakshak
 * fail-open hai — rakshak ki gadbad turn ko kabhi nahi rokti (sirf
 * woh jaanch chhoot jati hai); rakshak sirf tab rokta hai jab uske
 * paas pakka saboot ho (jaise repetition loop ya deterministic khaali
 * jawab).
 *
 * Android wale farak (asal se, saaf likhe):
 * - Empty guard ka cost-aware budget yaha BEKAAR hai: app ke paas
 *   pricing table nahi hai (asal `usage_pricing.py` port nahi hua),
 *   isliye cost hamesha "anjaan" rehti hai aur budget hamesha wahi
 *   rehta hai jo RetryPolicy deta hai (2 koshish). Deterministic-empty
 *   wali pehchan poori tarah chalti hai.
 * - Error classifier ke `shouldFallback` / `shouldRotateCredential`
 *   wale ilaaj abhi sirf natije me DARJ hote hain (TurnResult.errorKind
 *   + sandesh) — fallback chain / credential pool abhi app me nahi
 *   hain (§1 ke aage wale hisse), isliye loop un par abhi koi kadam
 *   nahi uthata. Wajah likhne ka fayda abhi bhi hai: user ko saaf
 *   pata chalta hai ki galti kis kisam ki hai aur kya karna hai.
 * - SSE ke do khaas codes (`provider_stream_non_json_data`,
 *   `provider_stream_empty_frame`) ka yaha koi alag rasta nahi:
 *   app ka chunk reader kharab line chup-chaap chhod deta hai
 *   (`OpenAiClient.chatCompletionChunkStream`), isliye poori tarah
 *   kharab stream khaali jawab ke roop me aata hai — use empty
 *   guard sambhalta hai.
 */

// ===========================================================================
// 1. Repetition guard — asal `agent/repetition_guard.py` ka port
// ===========================================================================

/**
 * Model ke jawab me repetition loop ki pehchan.
 *
 * Asal ka niyam: sirf LAMBE, poore ke poore repeat (60+ akshar) jo
 * jawab ke aadhe se zyada hisse ko dhak lein — wahi loop hai. Chhoti
 * baat-cheet, jaan-boojh kar dohraya gaya text ("X 50 baar kaho"),
 * table ki ek jaisi rows — inme se koi bhi nahi atakti.
 */
object RepetitionGuard {

    /** Isse chhote tukde par jaanch chalti hi nahi. */
    const val MIN_FRAGMENT_LENGTH = 400

    /** Exact-repeat window (60 akshar). */
    private const val REPEAT_WINDOW = 60

    /** Ek window kam se kam itni baar repeat ho toh signal hai. */
    private const val MIN_REPEAT_COUNT = 5

    /** "Repetition-dominated" = repeat wale hisse ka itna hissa. */
    private const val DOMINANCE_RATIO = 0.5

    /** Stop-path (poora jawab) par sirf isse bade loop roke jate hain. */
    const val STOP_PATH_MIN_CHARS = 16_000

    /** Live stream ki jaanch isse zyada peeche nahi dekhti. */
    const val STREAM_TAIL_CHARS = 4 * STOP_PATH_MIN_CHARS

    /** Runaway pehchan: itne se zyada alag lines nahi honi chahiye. */
    private const val RUNAWAY_DISTINCT_LINE_RATIO = 0.5

    /** Loop wala aadha jawab checkpoint me NAHI jata — iski jagah yeh line. */
    const val REPETITION_LOOP_INTERRUPTED =
        "[the reply degenerated into a repetition loop and was interrupted]"

    /**
     * True jab ek hi cheez ke kam se kam 5 exact repeat poore text ke
     * aadhe ya zyada hisse ko dhak lein. Chhote input par fail-open
     * (false — jaanch hi nahi chalti).
     */
    fun isRepetitionDominated(text: String): Boolean {
        val n = text.length
        if (n < MIN_FRAGMENT_LENGTH) return false
        if (isLineRepetitionDominated(text, n)) return true
        return isWindowCountDominated(text, n) || isPeriodicRunDominated(text, n)
    }

    /**
     * `isRepetitionDominated` se sakht: repeat ke saath line-dhancha
     * bhi loop jaisa hona chahiye — aadhi se zyada lines alag nahi
     * honi chahiye (alag-alag batch rows wale sahi jawab bach jate
     * hain). Stop-path par poora jawab phenkne ka faisla yahi karta hai.
     */
    fun isRunawayRepetition(text: String): Boolean {
        if (!isRepetitionDominated(text)) return false
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size < MIN_REPEAT_COUNT) return true // Line-dhancha hi nahi: ek-line loop.
        return lines.toSet().size <= lines.size * RUNAWAY_DISTINCT_LINE_RATIO
    }

    /** Ek hi line baar-baar aakar aadha text dhak le (aam echo roop). */
    private fun isLineRepetitionDominated(text: String, n: Int): Boolean {
        val counts = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .groupingBy { it }
            .eachCount()
        return counts.any { (line, c) ->
            c >= MIN_REPEAT_COUNT && c.toLong() * line.length >= n * DOMINANCE_RATIO
        }
    }

    /** Ek 60-akshar window itni baar aaye ki aadha text dhak jaye. */
    private fun isWindowCountDominated(text: String, n: Int): Boolean {
        val window = REPEAT_WINDOW
        val needed = max(MIN_REPEAT_COUNT, ceil(n * DOMINANCE_RATIO / window).toInt())
        val counts = HashMap<String, Int>()
        for (i in 0..n - window) {
            val key = text.substring(i, i + window)
            val c = (counts[key] ?: 0) + 1
            if (c >= needed) return true
            counts[key] = c
        }
        return false
    }

    /**
     * Lambe exact periodic run ki pehchan — barabar fasle wale anchors
     * se period nikaal kar run ko dono taraf phaila kar naapa jata hai,
     * taaki lambi repeat unit poori gini jaye (sirf 60 akshar nahi).
     */
    private fun isPeriodicRunDominated(text: String, n: Int): Boolean {
        val window = REPEAT_WINDOW
        val maxStart = n - window
        if (maxStart < 1) return false
        val maxAnchorSamples = 32
        val maxAnchorMatches = 8
        val sampleStep = max(1, (maxStart + maxAnchorSamples - 2) / (maxAnchorSamples - 1))
        val sampleStarts = (0..maxStart step sampleStep).toMutableList()
        if (sampleStarts.last() != maxStart) sampleStarts += maxStart

        // Pehle se nape aur khaarij kiye gaye run (left, right, period).
        val rejected = mutableListOf<Triple<Int, Int, Int>>()
        for (start in sampleStarts) {
            val anchor = text.substring(start, start + window)
            var searchFrom = start + 1
            repeat(maxAnchorMatches) {
                val match = text.indexOf(anchor, searchFrom)
                if (match < 0) return@repeat
                val period = match - start
                searchFrom = match + 1
                if (rejected.any { (lo, hi, p) -> lo <= start && start < hi && period % p == 0 }) {
                    return@repeat
                }
                val (left, right) = expandRun(text, n, start, period, window)
                if (right - left >= MIN_REPEAT_COUNT * period &&
                    right - left >= n * DOMINANCE_RATIO
                ) {
                    return true
                }
                rejected += Triple(left, right, period)
            }
        }
        return false
    }

    /** Ek jaani hui barabar window ko uske poore periodic run tak phailao. */
    private fun expandRun(text: String, n: Int, start: Int, period: Int, matched: Int): Pair<Int, Int> {
        var left = start
        while (left > 0 && text[left - 1] == text[left - 1 + period]) left--
        var right = start + matched
        while (right + period < n && text[right] == text[right + period]) right++
        return left to right + period
    }
}

/**
 * Live stream par stop-path wali jaanch — ek channel (dikhta text ya
 * reasoning) stream hote hue loop me phans jaye toh pakdo.
 *
 * Pehli jaanch 16,000 akshar par; uske baad fasla doguna hota hua ek
 * tail window tak. Har jaanch sirf aakhri tail padhti hai, isliye kul
 * kaam output ke hisaab se linear rehta hai.
 */
class RunawayStreamWatch {
    private var parts: MutableList<String> = mutableListOf()
    private var chars: Long = 0
    private var nextCheck: Long = RepetitionGuard.STOP_PATH_MIN_CHARS.toLong()

    /** Ek delta dalo; true milte hi channel runaway loop ban gaya hai. */
    fun feed(text: String): Boolean {
        if (text.isEmpty()) return false
        parts += text
        chars += text.length
        if (chars < nextCheck) return false
        nextCheck = chars + min(chars, RepetitionGuard.STREAM_TAIL_CHARS.toLong())
        val tail = parts.joinToString("").takeLast(RepetitionGuard.STREAM_TAIL_CHARS)
        parts = mutableListOf(tail)
        return RepetitionGuard.isRunawayRepetition(tail)
    }
}

/** Repetition loop par turn rokne ke liye phenka jane wala exception. */
class RepetitionLoopException :
    Exception(RepetitionGuard.REPETITION_LOOP_INTERRUPTED)

// ===========================================================================
// 2. Think scrubber — asal `agent/think_scrubber.py` ka port
// ===========================================================================

/** Model ke reasoning tag ke naam — har woh jagah jo reasoning chhupata hai, yahi list istemal kare. */
val THINK_TAG_NAMES: List<String> = listOf(
    "think", "thinking", "reasoning", "thought", "REASONING_SCRATCHPAD",
    "思考", "反思", "推理", "推敲"
)
val THINK_OPEN_TAGS: List<String> = THINK_TAG_NAMES.map { "<${it.lowercase()}>" }
val THINK_CLOSE_TAGS: List<String> = THINK_TAG_NAMES.map { "</${it.lowercase()}>" }

/**
 * Stream aate hue reasoning/thinking block saaf karne wala stateful scrubber.
 *
 * Regex poori string par sahi hai, par per-delta chalane se akela aaya
 * `<think>` mit jata hai aur aage ki state machine reasoning leak karne
 * lagti hai — isiliye yeh class delta ki seema par adhoore tag ko rok
 * kar rakhta hai jab tak woh sulajh na jaye. `flush()` woh prose
 * chhodta hai jo tag nahi nikla; har naye turn ke shuru me `reset()`.
 *
 * Niyam (asal jaisa):
 * - Band joda `<tag>...</tag>` kahin bhi ho, hamesha chhup jata hai.
 * - Bina band wala open tag sirf BLOCK BOUNDARY par block shuru karta
 *   hai (stream shuru / newline ke baad / sirf-whitespace wali line) —
 *   isliye prose me `<think>` ka zikr dabta nahi.
 * - Bina jode wala close tag hamesha shor hai — mit jata hai.
 */
class StreamingThinkScrubber {
    private val openTags: List<String> = THINK_OPEN_TAGS
    private val closeTags: List<String> = THINK_CLOSE_TAGS
    private val allTags: List<String> = openTags + closeTags
    private val maxTagLen: Int = allTags.maxOf { it.length }

    /** Bina jode wala close tag + peeche wali whitespace (shor). */
    private val orphanCloseRe = Regex(
        "(?:" + closeTags.joinToString("|") { Regex.escape(it) } + ")[ \t\n\r]*",
        RegexOption.IGNORE_CASE
    )

    private var inBlock: Boolean = false
    private var buf: String = ""
    private var lastEmittedEndedNewline: Boolean = true

    /** Aakhri feed() ne think block ke andar se kitna reasoning chhupaya (tags ke bina). */
    var lastHidden: String = ""
        private set

    fun reset() {
        inBlock = false
        buf = ""
        lastEmittedEndedNewline = true
        lastHidden = ""
    }

    /**
     * Ek delta dalo; saaf dikhta hissa wapas ("" jab sab reasoning ho
     * ya rok kar rakha gaya ho).
     */
    fun feed(text: String): String {
        lastHidden = ""
        if (text.isEmpty()) return ""
        var b = buf + text
        buf = ""
        val out = mutableListOf<String>()
        val hidden = mutableListOf<String>()

        while (b.isNotEmpty()) {
            if (inBlock) {
                val (closeIdx, closeLen) = findFirstTag(b, closeTags)
                if (closeIdx == -1) {
                    // Close abhi nahi aaya: adhoore close-tag prefix ko roko; baaki reasoning hai.
                    hidden += holdPartial(b, closeTags)
                    break
                }
                hidden += b.substring(0, closeIdx)
                b = b.substring(closeIdx + closeLen)
                inBlock = false
                continue
            }

            // Pehle: band joda kahin bhi (line ke beech me bhi — lagbhag
            // pakka leaked reasoning hai). Phir: block boundary par
            // khula tag. Jo pehle aaye, woh jeette.
            val pair = findEarliestClosedPair(b)
            val (openIdx, openLen) = findOpenAtBoundary(b, out)
            if (pair != null && (openIdx == -1 || pair.first <= openIdx)) {
                emit(out, b.substring(0, pair.first))
                // Pair ke tags poore `<name>` / `</name>` hain: beech ka text hi chhupa hissa hai.
                hidden += b.substring(
                    b.indexOf('>', pair.first) + 1,
                    b.lastIndexOf('<', pair.second - 1)
                )
                b = b.substring(pair.second)
                continue
            }
            if (openIdx != -1) {
                emit(out, b.substring(0, openIdx))
                inBlock = true
                b = b.substring(openIdx + openLen)
                continue
            }

            // Koi suljha hua tag nahi: aakhri adhoora-tag prefix rok kar baaki chhod do.
            emit(out, holdPartial(b, allTags))
            break
        }

        lastHidden = hidden.joinToString("")
        return out.joinToString("")
    }

    /**
     * Stream khatm: bina band wale block ke andar ka roka hua content
     * phenk diya jata hai (aadha reasoning leak karne se kata jawab
     * behtar hai); warna poonchh waisi ki waisi chhooti hai. Hamesha
     * boundary flag reset karta hai — ek turn ke andar retry flush
     * karke dobara stream kare toh nayi stream ka pehla `<think>`
     * beech-line jaisa na lage.
     */
    fun flush(): String {
        val tail = if (inBlock) "" else buf
        buf = ""
        inBlock = false
        lastEmittedEndedNewline = true
        return if (tail.isEmpty()) "" else stripOrphanCloseTags(tail)
    }

    // -- andar ke sahayak --

    private fun emit(out: MutableList<String>, text: String) {
        val stripped = stripOrphanCloseTags(text)
        if (stripped.isNotEmpty()) {
            out += stripped
            lastEmittedEndedNewline = stripped.endsWith("\n")
        }
    }

    /** Aakhri adhoora-tag prefix ko `buf` me le jao; baaki wapas. */
    private fun holdPartial(b: String, tags: List<String>): String {
        val held = maxPartialSuffix(b, tags)
        buf = if (held > 0) b.takeLast(held) else ""
        return if (held > 0) b.dropLast(held) else b
    }

    /** Tags me sabse pehle aane wale tag ka (index, length), ya (-1, 0). */
    private fun findFirstTag(b: String, tags: List<String>): Pair<Int, Int> {
        val lower = b.lowercase()
        return tags.mapNotNull { tag ->
            val idx = lower.indexOf(tag)
            if (idx == -1) null else idx to tag.length
        }.minByOrNull { it.first } ?: (-1 to 0)
    }

    /** Sabse pehle wale `<tag>...</tag>` jode ka (shuru, khatm), ya null. */
    private fun findEarliestClosedPair(b: String): Pair<Int, Int>? {
        val lower = b.lowercase()
        val pairs = mutableListOf<Pair<Int, Int>>()
        for ((openTag, closeTag) in openTags.zip(closeTags)) {
            val openIdx = lower.indexOf(openTag)
            if (openIdx == -1) continue
            val closeIdx = lower.indexOf(closeTag, openIdx + openTag.length)
            if (closeIdx != -1) pairs += openIdx to closeIdx + closeTag.length
        }
        return pairs.minByOrNull { it.first }
    }

    /** Block-boundary par sabse pehle wale khule tag ka (index, length), ya (-1, 0). */
    private fun findOpenAtBoundary(b: String, alreadyEmitted: List<String>): Pair<Int, Int> {
        val lower = b.lowercase()
        val hits = mutableListOf<Pair<Int, Int>>()
        for (tag in openTags) {
            var idx = lower.indexOf(tag)
            while (idx != -1 && !isBlockBoundary(b, idx, alreadyEmitted)) {
                idx = lower.indexOf(tag, idx + 1)
            }
            if (idx != -1) hits += idx to tag.length
        }
        return hits.minByOrNull { it.first } ?: (-1 to 0)
    }

    /**
     * True jab `idx` block boundary ho: position 0 — pehle wali emission
     * newline par khatm hui ho (ya kuch emit hi na hua ho); ya us line
     * par usse pehle sirf whitespace ho (line me newline na ho toh
     * pehli emission ka bhi newline par khatm hona zaroori hai).
     */
    private fun isBlockBoundary(b: String, idx: Int, alreadyEmitted: List<String>): Boolean {
        val priorNewline = alreadyEmitted.lastOrNull()?.endsWith("\n")
            ?: lastEmittedEndedNewline
        if (idx == 0) return priorNewline
        val preceding = b.substring(0, idx)
        val lastNl = preceding.lastIndexOf('\n')
        return (if (lastNl == -1) priorNewline else true) &&
            preceding.substring(lastNl + 1).isBlank()
    }

    /** `buf` ka sabse lamba suffix jo kisi tag ka sakht prefix ho. */
    private fun maxPartialSuffix(b: String, tags: List<String>): Int {
        val lower = b.lowercase()
        for (i in min(lower.length, maxTagLen - 1) downTo 1) {
            val suffix = lower.takeLast(i)
            if (tags.any { tag -> tag.length > i && tag.startsWith(suffix) }) return i
        }
        return 0
    }

    /** Bina jode wale close tag (hamesha shor) + peeche wali whitespace hatao. */
    private fun stripOrphanCloseTags(text: String): String =
        if ("</" in text) orphanCloseRe.replace(text, "") else text

    companion object {
        /**
         * Poori string se think block saaf karo — band jode, boundary
         * par khula block, bina jode wale close tags (non-streaming
         * jawab ke liye; asal final-response stripper ka roop).
         */
        fun stripThinkBlocks(text: String): String {
            if (text.isEmpty()) return text
            val scrubber = StreamingThinkScrubber()
            return scrubber.feed(text) + scrubber.flush()
        }
    }
}

// ===========================================================================
// 3. Empty-response guard — asal `agent/empty_response_guard.py` ka port
// ===========================================================================

/**
 * Khaali jawab par deterministic pehchan + retry budget.
 *
 * Asal ke do rakshak, dono fail-open:
 * 1. **Deterministic-empty:** lagatar do khaali jawab, dono me usage
 *    maujood aur output_tokens == 0, ek hi (model, provider,
 *    finish_reason) se — toh baaki retry chhodo, seedha ruk jao
 *    (portal ke peeche wala mana hua jawab dobara koshish se nahi
 *    badlega). Usage na ho toh dono baar kuch bhi generate na hua ho
 *    (na content, na reasoning) — tab bhi deterministic. Mila-jula
 *    saboot ho toh poora budget rehta hai.
 * 2. **Cost-aware budget:** ek khaali koshish ki andaza laagat
 *    threshold ($0.25) se upar ho toh budget 3 se 1 — **yaha bekaar
 *    hai** (app me pricing table nahi; cost hamesha "anjaan", budget
 *    hamesha RetryPolicy wala rehta hai). Sirf isliye likha hai taaki
 *    koi yeh na samjhe ki hissa chhoot gaya.
 *
 * State ek lagatar khaali streak tak seemit hai: koi bhi bhara hua
 * jawab ya tool ki kamyabi streak saaf kar deti hai (`resetStreak` —
 * loop wahi bulata hai). Har turn ka apna guard banta hai.
 */
class EmptyResponseGuard {

    private data class EmptyAttempt(
        val model: String,
        val provider: String,
        val finishReason: String,
        val usagePresent: Boolean,
        val zeroOutput: Boolean,
        val observedGeneration: Boolean
    ) {
        val signature: Triple<String, String, String>
            get() = Triple(model, provider, finishReason)
    }

    private val attempts = mutableListOf<EmptyAttempt>()

    /**
     * Ek khaali completion darj karo. `usage` provider se aaya hisaab
     * hai (na ho toh null); `observedGeneration` true ho toh model ne
     * kuch toh generate kiya tha (content ya reasoning) — aisa jawab
     * deterministic-empty nahi gina jata.
     */
    fun recordEmptyAttempt(
        model: String,
        provider: String,
        finishReason: String,
        usage: UsageDto?,
        observedGeneration: Boolean
    ) {
        val (usagePresent, zeroOutput) = zeroOutput(usage)
        attempts += EmptyAttempt(
            model = model,
            provider = provider,
            finishReason = finishReason,
            usagePresent = usagePresent,
            zeroOutput = zeroOutput,
            observedGeneration = observedGeneration
        )
    }

    /**
     * True jab ab tak ki streak deterministic lage: kam se kam 2
     * koshish, ek hi signature, aur ya toh sab usage se zero-output
     * saabit hon, ya sab me usage hi na ho aur kuch generate na hua ho.
     */
    fun isDeterministicEmpty(): Boolean {
        if (attempts.size < 2) return false
        val first = attempts[0]
        val sameSignature = attempts.all { it.signature == first.signature }
        val usageProvesEmpty = attempts.all { it.usagePresent && it.zeroOutput }
        val responseProvesEmpty = attempts.all { !it.usagePresent && !it.observedGeneration }
        return sameSignature && (usageProvesEmpty || responseProvesEmpty)
    }

    /** Nayi streak — bhara jawab ya tool kamyabi par loop bulata hai. */
    fun resetStreak() {
        attempts.clear()
    }

    /**
     * (usage maujood, output zero) — fail-open: usage na ho, ya
     * prompt tokens hi na hon (khaali usage object — kuch proxies
     * aisa bhejte hain), toh (false, false).
     *
     * Note: asal me reasoning tokens bhi gine jate hain (reasoning-only
     * jawab deterministic-empty NAHI hota); app ke UsageDto me
     * reasoning_tokens field hi nahi hai, isliye yaha sirf
     * completion_tokens dekha jata hai.
     */
    private fun zeroOutput(usage: UsageDto?): Pair<Boolean, Boolean> {
        if (usage == null) return false to false
        val output = usage.completionTokens ?: return false to false
        if ((usage.promptTokens ?: 0) <= 0) return false to false
        return true to (output == 0)
    }
}

// ===========================================================================
// 4. Error classifier — asal `agent/error_classifier.py` ka chhota roop
// ===========================================================================

/**
 * API call fail hone ki wajah — ilaaj ka faisla isse hota hai (retry,
 * credential badlo, fallback, compress, ruk jao). Asal taxonomy ka woh
 * hissa jo OpenAI-compatible chat-completions raste par lagta hai;
 * provider-khaas aur Responses/Codex wale hisse isme nahi hain (woh
 * raaste abhi app me hain hi nahi).
 */
enum class FailoverReason {
    /** 401/403 — key badlo/refresh karo (dobara koshish bekaar). */
    AUTH,
    /** Auth refresh ke baad bhi fail — ruk jao. */
    AUTH_PERMANENT,
    /** 402 ya credits khatm — turant dusri key, nahi toh ruk jao. */
    BILLING,
    /** 429 / quota — ruk kar dobara, phir dusri key. */
    RATE_LIMIT,
    /** 403 WAF/CDN/proxy se — key theek hai, dusra rasta chahiye. */
    UPSTREAM_BLOCKED,
    /** 503/529 — provider bhara hua, key theek hai. */
    OVERLOADED,
    /** 500/502 — server ki galti, dobara koshish karo. */
    SERVER_ERROR,
    /** Connect/read timeout — dobara koshish karo. */
    TIMEOUT,
    /** Certificate verify fail — fail fast, guidance ke saath. */
    SSL_CERT_VERIFICATION,
    /** Context bahut bada — compress karo, failover nahi. */
    CONTEXT_OVERFLOW,
    /** 413 — payload compress karo. */
    PAYLOAD_TOO_LARGE,
    /** Tasveer provider ki seema se badi — chhoti karke dobara. */
    IMAGE_TOO_LARGE,
    /** Tasveer decode hi nahi hoti — hata kar dobara (chhoti karna bekaar). */
    IMAGE_CORRUPT,
    /** 404 ya invalid model — dusra model chuno. */
    MODEL_NOT_FOUND,
    /** Provider ki policy ne endpoint hi band kar diya — dusra rasta. */
    PROVIDER_POLICY_BLOCKED,
    /** Provider ke safety filter ne prompt roka — sawal badlo. */
    CONTENT_POLICY_BLOCKED,
    /** Is account ko yeh model nahi mil sakta — dusri key, phir fallback. */
    MODEL_ENTITLEMENT,
    /** 400 bad request — ruk jao ya saaf karke dobara. */
    FORMAT_ERROR,
    /** Roles ka kram toota — jod kar dobara. */
    ROLE_ALTERNATION,
    /** Tool wale sandesh me list-type content mana — text karke dobara. */
    MULTIMODAL_TOOL_CONTENT,
    /** Baant nahi paye — ruk kar dobara koshish karo. */
    UNKNOWN
}

/**
 * Baanti hui galti + ilaaj ke nishan. Retry loop inhe dobara
 * baantne ke bajay seedha padhta hai.
 */
data class ClassifiedError(
    val reason: FailoverReason,
    val statusCode: Int? = null,
    val provider: String = "",
    val model: String = "",
    /** Asal sandesh (provider se jaisa aaya). */
    val message: String = "",
    val retryable: Boolean = true,
    val shouldCompress: Boolean = false,
    val shouldRotateCredential: Boolean = false,
    val shouldFallback: Boolean = false
) {
    /** User ko dikhane layak chhoti saaf line (galti ki asal wajah + kya kare). */
    val userMessage: String
        get() = when (reason) {
            FailoverReason.AUTH -> "key galat ya khatm hai — Settings me key badlo"
            FailoverReason.AUTH_PERMANENT -> "is account se ab aur nahi chalega — dusra account/key chahiye"
            FailoverReason.BILLING -> "credits/balance khatm hai — provider par top-up chahiye"
            FailoverReason.RATE_LIMIT -> "server ne rate-limit lagayi hai — thodi der baad dobara koshish karo"
            FailoverReason.UPSTREAM_BLOCKED -> "beech wala server (WAF/CDN) rok raha hai — key theek hai, dusra rasta chahiye"
            FailoverReason.OVERLOADED -> "provider abhi bhara hua hai — thodi der baad dobara koshish karo"
            FailoverReason.SERVER_ERROR -> "provider ke server ki galti — dobara koshish karo"
            FailoverReason.TIMEOUT -> "server tak baat nahi pahunchee (timeout) — network/server phir try karo"
            FailoverReason.SSL_CERT_VERIFICATION -> "server ka certificate verify nahi hua — network/proxy ki jaanch karo"
            FailoverReason.CONTEXT_OVERFLOW -> "baat-cheet bahut lambi ho gayi — purani baat ka saar banaya jayega"
            FailoverReason.PAYLOAD_TOO_LARGE -> "bheja gaya data bahut bada hai — chhota karke dobara koshish karo"
            FailoverReason.IMAGE_TOO_LARGE -> "tasveer bahut badi hai — chhoti karke dobara koshish karo"
            FailoverReason.IMAGE_CORRUPT -> "tasveer kharab hai — dobara bhej kar dekho"
            FailoverReason.MODEL_NOT_FOUND -> "yeh model is provider par nahi hai — dusra model chuno"
            FailoverReason.PROVIDER_POLICY_BLOCKED -> "provider ki policy is request ko rok rahi hai — dusra rasta chahiye"
            FailoverReason.CONTENT_POLICY_BLOCKED -> "provider ne is sawal ko safety filter se roka — sawal badal kar dobara koshish karo"
            FailoverReason.MODEL_ENTITLEMENT -> "is account ko yeh model istemal karne ki anumati nahi — dusra model ya key chahiye"
            FailoverReason.FORMAT_ERROR -> "request galat bani — dobara koshish bekaar"
            FailoverReason.ROLE_ALTERNATION -> "provider ko roles ka kram chahiye — dobara koshish karo"
            FailoverReason.MULTIMODAL_TOOL_CONTENT -> "provider tool wale sandesh me tasveer nahi leta — dobara koshish karo"
            FailoverReason.UNKNOWN -> "anjaan galti — dobara koshish karo"
        }
}

/**
 * Priority-ordered pipeline: ek API exception ko [ClassifiedError] me
 * badlo. Asal `classify_api_error` ka woh hissa jo app ke raste par
 * lagta hai — status-code pehle, phir sandesh ke patterns, phir
 * exception ke type. Har stage pehle-hit jeet-ta hai; kuch na mile
 * toh UNKNOWN (retryable — ruk kar dobara).
 *
 * Note: asal me plugin hook aur provider-profile hook bhi hote hain
 * (classification se pehle); app me woh hook abhi nahi hain, isliye
 * pipeline seedha built-in niyamo se chalta hai.
 */
object ErrorClassifier {

    // -- pattern tables (lowercase substring; asal se liye gaye) --

    private val BILLING_PATTERNS = listOf(
        "insufficient credits", "insufficient_quota", "insufficient balance",
        "credit balance", "credits exhausted", "credits have been exhausted",
        "requires available credits", "account balance is too low",
        "no usable credits", "top up your credits", "payment required",
        "billing hard limit", "exceeded your current quota",
        "account is deactivated", "plan does not include",
        "out of extra usage", "out of funds", "run out of funds",
        "balance_depleted", "budget limit exceeded", "hard billing limit",
        "model_not_supported_on_free_tier", "not available on the free tier"
    )
    private val BILLING_CODES = setOf(
        "insufficient_quota", "billing_not_active", "payment_required",
        "insufficient_credits", "no_usable_credits", "balance_depleted",
        "model_not_supported_on_free_tier", "member_spend_cap_exceeded",
        "terminal_quota_exhausted", "credit_balance_exhausted",
        "organization_spend_limit_exceeded", "organization_usage_limit_exceeded",
        "project_spend_limit_exceeded", "insufficient_credits_for_paid_model"
    )
    private val RATE_LIMIT_PATTERNS = listOf(
        "rate limit", "rate_limit", "too many requests", "throttled",
        "requests per minute", "tokens per minute", "requests per day",
        "try again in", "please retry after", "resource exhausted",
        "resource_exhausted", "resource-exhausted", "resourceexhausted",
        "rate increased too quickly", "throttlingexception",
        "too many concurrent requests", "throttling"
    )
    private val OVERLOADED_PATTERNS = listOf(
        "overloaded", "temporarily overloaded", "service is temporarily overloaded",
        "service may be temporarily overloaded", "server is overloaded",
        "server overloaded", "server overload", "server_overload",
        "service overloaded", "service is overloaded", "upstream overloaded",
        "currently overloaded", "at capacity", "over capacity"
    )
    private val CONTEXT_OVERFLOW_PATTERNS = listOf(
        "context length", "context size", "maximum context", "token limit",
        "too many tokens", "reduce the length", "exceeds the limit",
        "context window", "prompt is too long", "prompt exceeds max length",
        "max_tokens", "maximum number of tokens", "exceeds the max_model_len",
        "max_model_len", "prompt length", "input is too long",
        "maximum model length", "context length exceeded", "truncating input",
        "maximum allowed input length", "max input token",
        "exceeds the maximum number of input tokens"
    )
    private val AUTH_PATTERNS = listOf(
        "invalid api key", "invalid_api_key", "gateway_auth_failed",
        "authentication", "unauthorized", "forbidden", "invalid token",
        "token expired", "token revoked", "access denied"
    )
    private val MODEL_NOT_FOUND_PATTERNS = listOf(
        "is not a valid model", "invalid model", "model not found",
        "model_not_found", "does not exist", "no such model",
        "unknown model", "unsupported model",
        "no endpoints found that support tool use", "is no longer free"
    )
    private val CONTENT_POLICY_PATTERNS = listOf(
        "flagged for possible cybersecurity risk", "trusted access for cyber",
        "violates our usage policies", "violates openai's usage policies",
        "your request was flagged by", "prompt was flagged by our safety",
        "responses cannot be generated due to safety", "content_filter",
        "responsibleaipolicyviolation", "new_sensitive", "content exists risk"
    )
    private val PAYLOAD_TOO_LARGE_PATTERNS = listOf(
        "request entity too large", "payload too large", "error code: 413",
        "request_too_large", "request exceeds the maximum size"
    )
    private val ROLE_ALTERNATION_PATTERNS = listOf(
        "roles must alternate", "role must alternate", "must alternate between",
        "consecutive user messages", "consecutive messages with the same role",
        "consecutive messages of the same role", "same role in a row",
        "multiple user messages in a row", "adjacent messages with the same role"
    )
    private val MALFORMED_TOOL_ARGS_PATTERNS = listOf(
        "invalid tool call arguments", "invalid tool_call arguments",
        "invalid tool_calls arguments", "invalid function call arguments",
        "invalid function_call arguments", "tool call arguments are invalid",
        "tool_call arguments are invalid", "function call arguments are invalid",
        "function_call arguments are invalid"
    )
    private val IMAGE_TOO_LARGE_PATTERNS = listOf(
        "image exceeds", "image too large", "image_too_large",
        "image size exceeds", "image dimensions exceed",
        "dimensions exceed max allowed size", "max allowed size: 8000",
        "media exceeds", "media too large", "patches after processing",
        "make sure your payload is below", "streamreadconstraints.getmaxstringlength"
    )
    private val IMAGE_CORRUPT_PATTERNS = listOf(
        "invalid png image", "invalid jpeg image",
        "base64 string of provided image cannot be decoded",
        "downloaded response does not contain a valid jpg, png, webp, or ico image"
    )
    private val MULTIMODAL_TOOL_CONTENT_PATTERNS = listOf(
        "text is not set", "tool message content must be a string",
        "tool content must be a string", "tool message must be a string",
        "expected string, got list", "expected string, got array",
        "tool_call.content must be string", "tool.content.str",
        "input should be a valid string",
        "chatcompletionrequesttoolmessagecontent"
    )
    private val MEMORY_CEILING_PATTERNS = listOf(
        "memory guard", "memory limit exceeded", "memory_guard_tier",
        "dynamic ceiling", "memory ceiling", "available memory",
        "out of memory", "insufficient memory", "prefill would require",
        "predicted peak would", "prefill safety cap", "metal_cap"
    )
    private val TIMEOUT_PATTERNS = listOf(
        "timed out", "turn timed out", "request timed out",
        "deadline exceeded", "operation timed out", "upstream timed out"
    )
    private val CONNECTION_PATTERNS = listOf(
        "connection refused", "econnrefused", "no route to host",
        "network is unreachable", "network unreachable",
        "name or service not known", "temporary failure in name resolution",
        "nodename nor servname provided", "getaddrinfo failed",
        "getaddrinfo enotfound", "eai_again", "fetch failed",
        "failed to fetch", "upstream connect error"
    )
    private val SSL_CERT_PATTERNS = listOf(
        "certificate verify failed", "certificate_verify_failed",
        "unable to get local issuer certificate", "self-signed certificate",
        "self signed certificate", "certificate has expired",
        "hostname mismatch, certificate is not valid",
        "unable to verify the first certificate"
    )
    private val SSL_TRANSIENT_PATTERNS = listOf(
        "bad record mac", "ssl alert", "tls alert", "ssl handshake failure",
        "tlsv1 alert", "sslv3 alert", "bad_record_mac", "ssl_alert",
        "tls_alert", "tls_alert_internal_error", "[ssl:"
    )
    private val UPSTREAM_BLOCKED_PATTERNS = listOf(
        "your request was blocked", "request blocked",
        "sorry, you have been blocked",
        "enable javascript and cookies to continue",
        "cdn-cgi/challenge-platform", "cf-browser-verification",
        "challenge-error-text", "__cf_chl", "cf-error-details",
        "attention required! | cloudflare"
    )
    private val EMPTY_PROVIDER_RESPONSE_PATTERNS = listOf(
        "returned an empty response", "empty response despite retries",
        "provider returned an empty response",
        "model returning empty responses", "empty response stream"
    )
    private val REQUEST_VALIDATION_PATTERNS = listOf(
        "unknown parameter", "unsupported parameter",
        "unrecognized request argument", "invalid_request_error",
        "unknown_parameter", "unsupported_parameter"
    )
    private val PROVIDER_POLICY_PATTERNS = listOf(
        "no endpoints available matching your guardrail",
        "no endpoints available matching your data policy",
        "no endpoints found matching your data policy"
    )
    private val ACCOUNT_POLICY_BLOCK_PATTERNS = listOf(
        "blocked for a previous policy violation"
    )
    private val SERVER_DISCONNECT_PATTERNS = listOf(
        "server disconnected", "peer closed connection",
        "connection reset by peer", "connection was closed",
        "network connection lost", "unexpected eof", "incomplete chunked read"
    )
    private val STREAM_RENDER_ERROR_PATTERNS = listOf(
        "error rendering", "rendering prompt", "jinja template", "jinja render"
    )

    // -- verdict shortcuts (asal ke `_V_*` wale) --

    private fun v(
        reason: FailoverReason,
        retryable: Boolean = true,
        shouldCompress: Boolean = false,
        shouldRotateCredential: Boolean = false,
        shouldFallback: Boolean = false
    ) = Quad(reason, retryable, shouldCompress, shouldRotateCredential, shouldFallback)

    private data class Quad(
        val reason: FailoverReason,
        val retryable: Boolean,
        val shouldCompress: Boolean,
        val shouldRotateCredential: Boolean,
        val shouldFallback: Boolean
    )

    private val V_BILLING = v(FailoverReason.BILLING, retryable = false, shouldRotateCredential = true, shouldFallback = true)
    private val V_RATE_LIMIT = v(FailoverReason.RATE_LIMIT, shouldRotateCredential = true, shouldFallback = true)
    private val V_AUTH_ROTATE = v(FailoverReason.AUTH, retryable = false, shouldRotateCredential = true, shouldFallback = true)
    private val V_MODEL_NOT_FOUND = v(FailoverReason.MODEL_NOT_FOUND, retryable = false, shouldFallback = true)
    private val V_UPSTREAM_BLOCKED = v(FailoverReason.UPSTREAM_BLOCKED, retryable = false, shouldFallback = true)
    private val V_CONTENT_BLOCKED = v(FailoverReason.CONTENT_POLICY_BLOCKED, retryable = false, shouldFallback = true)
    private val V_POLICY_BLOCKED = v(FailoverReason.PROVIDER_POLICY_BLOCKED, retryable = false, shouldFallback = true)
    private val V_FORMAT_ERROR = v(FailoverReason.FORMAT_ERROR, retryable = false, shouldFallback = true)
    private val V_MALFORMED_TOOL_ARGS = v(FailoverReason.FORMAT_ERROR, retryable = false, shouldFallback = false)
    private val V_SSL_CERT = v(FailoverReason.SSL_CERT_VERIFICATION, retryable = false, shouldFallback = true)
    private val V_CONTEXT_OVERFLOW = v(FailoverReason.CONTEXT_OVERFLOW, shouldCompress = true)
    private val V_PAYLOAD_TOO_LARGE = v(FailoverReason.PAYLOAD_TOO_LARGE, shouldCompress = true)
    private val V_OVERLOADED = v(FailoverReason.OVERLOADED)
    private val V_SERVER_ERROR = v(FailoverReason.SERVER_ERROR)
    private val V_TIMEOUT = v(FailoverReason.TIMEOUT)
    private val V_UNKNOWN = v(FailoverReason.UNKNOWN)

    /** Ek API exception ko baanto — pehle status, phir sandesh, phir type. */
    fun classify(error: Throwable, provider: String = "", model: String = ""): ClassifiedError {
        val rawMessage = error.message ?: ""
        val msg = rawMessage.lowercase()
        val status = (error as? OpenAiClientException)?.statusCode
        val code = extractCode(msg)

        // Sabse pehle: provider ke safety/account block (status se upar).
        if (CONTENT_POLICY_PATTERNS.any { it in msg }) return build(V_CONTENT_BLOCKED, status, provider, model, rawMessage)
        if (ACCOUNT_POLICY_BLOCK_PATTERNS.any { it in msg }) return build(V_POLICY_BLOCKED, status, provider, model, rawMessage)

        if (status != null) {
            val byStatus = classifyByStatus(status, msg, code)
            if (byStatus != null) return build(byStatus, status, provider, model, rawMessage)
        }

        // Status-less raasta — sirf sandesh + type.
        val byMessage = classifyByMessage(msg)
        if (byMessage != null) return build(byMessage, status, provider, model, rawMessage)

        // Transport type (OkHttp IOException ke roop) — sandesh khaali ho toh bhi.
        val typeName = error::class.simpleName ?: ""
        if ("Timeout" in typeName || "SocketTimeout" in typeName) {
            return build(V_TIMEOUT, status, provider, model, rawMessage)
        }
        if ("SSL" in typeName) {
            return build(
                if (SSL_CERT_PATTERNS.any { it in msg }) V_SSL_CERT else V_TIMEOUT,
                status, provider, model, rawMessage
            )
        }
        if ("Connect" in typeName || "UnknownHost" in typeName || "NoRouteToHost" in typeName) {
            return build(V_TIMEOUT, status, provider, model, rawMessage)
        }
        return build(V_UNKNOWN, status, provider, model, rawMessage)
    }

    private fun build(
        quad: Quad, status: Int?, provider: String, model: String, message: String
    ) = ClassifiedError(
        reason = quad.reason,
        statusCode = status,
        provider = provider,
        model = model,
        message = message,
        retryable = quad.retryable,
        shouldCompress = quad.shouldCompress,
        shouldRotateCredential = quad.shouldRotateCredential,
        shouldFallback = quad.shouldFallback
    )

    /** Structured error code nikaalo (jaise `"code": "insufficient_quota"`). */
    private fun extractCode(msg: String): String {
        val idx = msg.indexOf("\"code\"")
        if (idx == -1) return ""
        val after = msg.substring(idx + 6).trimStart(' ', ':', '"', '\'')
        return after.takeWhile { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' || it == ':' }
    }

    private fun classifyByStatus(status: Int, msg: String, code: String): Quad? {
        // Structured code pehle (kuch providers body me code bhejte hain).
        if (code.isNotEmpty()) {
            if (code in BILLING_CODES) return V_BILLING
            if (code in setOf("resource_exhausted", "throttled", "rate_limit_exceeded")) {
                return v(FailoverReason.RATE_LIMIT, shouldRotateCredential = true)
            }
            if (code in setOf("model_not_found", "model_not_available", "invalid_model")) {
                return V_MODEL_NOT_FOUND
            }
            if (code in setOf("context_length_exceeded", "max_tokens_exceeded")) {
                return V_CONTEXT_OVERFLOW
            }
            if (code == "invalid_encrypted_content") return V_FORMAT_ERROR
        }
        return when (status) {
            429 -> if (OVERLOADED_PATTERNS.any { it in msg }) V_OVERLOADED else V_RATE_LIMIT
            402 -> V_BILLING
            401, 403 -> {
                if (status == 403 && UPSTREAM_BLOCKED_PATTERNS.any { it in msg }) V_UPSTREAM_BLOCKED
                else if (BILLING_PATTERNS.any { it in msg }) V_BILLING
                else if ("personal-team-blocked:spending-limit" in msg) V_BILLING
                else V_AUTH_ROTATE
            }
            404 -> when {
                BILLING_PATTERNS.any { it in msg } -> V_BILLING
                PROVIDER_POLICY_PATTERNS.any { it in msg } -> V_POLICY_BLOCKED
                else -> V_MODEL_NOT_FOUND
            }
            413 -> V_PAYLOAD_TOO_LARGE
            400 -> classify400(msg)
            503, 529 -> V_OVERLOADED
            500, 502, 504 -> classify5xx(msg)
            408 -> V_TIMEOUT
            else -> if (status >= 500) V_SERVER_ERROR else null
        }
    }

    /** 400 ke andar deterministic request-shape pehle, phir baaki. */
    private fun classify400(msg: String): Quad {
        if (ROLE_ALTERNATION_PATTERNS.any { it in msg }) return V_FORMAT_ERROR
        if (MALFORMED_TOOL_ARGS_PATTERNS.any { it in msg }) return V_MALFORMED_TOOL_ARGS
        if (MULTIMODAL_TOOL_CONTENT_PATTERNS.any { it in msg }) {
            return v(FailoverReason.MULTIMODAL_TOOL_CONTENT)
        }
        if (IMAGE_CORRUPT_PATTERNS.any { it in msg }) return v(FailoverReason.IMAGE_CORRUPT)
        if (IMAGE_TOO_LARGE_PATTERNS.any { it in msg }) return v(FailoverReason.IMAGE_TOO_LARGE)
        if (PROVIDER_POLICY_PATTERNS.any { it in msg }) return V_POLICY_BLOCKED
        if (MODEL_NOT_FOUND_PATTERNS.any { it in msg }) return V_MODEL_NOT_FOUND
        if (RATE_LIMIT_PATTERNS.any { it in msg }) return V_RATE_LIMIT
        if (BILLING_PATTERNS.any { it in msg }) return V_BILLING
        if (CONTEXT_OVERFLOW_PATTERNS.any { it in msg }) return V_CONTEXT_OVERFLOW
        if (REQUEST_VALIDATION_PATTERNS.any { it in msg }) return V_FORMAT_ERROR
        if ("model is not supported when using codex with a chatgpt account" in msg) {
            return v(FailoverReason.MODEL_ENTITLEMENT, retryable = false, shouldRotateCredential = true, shouldFallback = true)
        }
        return V_FORMAT_ERROR
    }

    /** 5xx ke andar overflow wale sandesh compression ki taraf jate hain. */
    private fun classify5xx(msg: String): Quad {
        if (EMPTY_PROVIDER_RESPONSE_PATTERNS.any { it in msg }) return V_SERVER_ERROR
        if (MEMORY_CEILING_PATTERNS.any { it in msg }) return V_OVERLOADED
        if (CONTEXT_OVERFLOW_PATTERNS.any { it in msg }) return V_CONTEXT_OVERFLOW
        if (REQUEST_VALIDATION_PATTERNS.any { it in msg }) return V_FORMAT_ERROR
        return V_SERVER_ERROR
    }

    /** Status-less sandesh wala raasta — order asal jaisa (overload pehle, timeout aakhir). */
    private fun classifyByMessage(msg: String): Quad? {
        if (MEMORY_CEILING_PATTERNS.any { it in msg }) return V_OVERLOADED
        if (PAYLOAD_TOO_LARGE_PATTERNS.any { it in msg }) return V_PAYLOAD_TOO_LARGE
        if (ROLE_ALTERNATION_PATTERNS.any { it in msg }) return V_FORMAT_ERROR
        if (STREAM_RENDER_ERROR_PATTERNS.any { it in msg }) return V_FORMAT_ERROR
        if (MULTIMODAL_TOOL_CONTENT_PATTERNS.any { it in msg }) {
            return v(FailoverReason.MULTIMODAL_TOOL_CONTENT)
        }
        if (IMAGE_CORRUPT_PATTERNS.any { it in msg }) return v(FailoverReason.IMAGE_CORRUPT)
        if (IMAGE_TOO_LARGE_PATTERNS.any { it in msg }) return v(FailoverReason.IMAGE_TOO_LARGE)
        if (OVERLOADED_PATTERNS.any { it in msg }) return V_OVERLOADED
        if (BILLING_PATTERNS.any { it in msg }) return V_BILLING
        if (RATE_LIMIT_PATTERNS.any { it in msg }) return V_RATE_LIMIT
        if (EMPTY_PROVIDER_RESPONSE_PATTERNS.any { it in msg }) return V_SERVER_ERROR
        if (CONTEXT_OVERFLOW_PATTERNS.any { it in msg }) return V_CONTEXT_OVERFLOW
        if (AUTH_PATTERNS.any { it in msg }) return V_AUTH_ROTATE
        if (PROVIDER_POLICY_PATTERNS.any { it in msg }) return V_POLICY_BLOCKED
        if (MODEL_NOT_FOUND_PATTERNS.any { it in msg }) return V_MODEL_NOT_FOUND
        if (TIMEOUT_PATTERNS.any { it in msg }) return V_TIMEOUT
        if (CONNECTION_PATTERNS.any { it in msg }) return V_TIMEOUT
        if (SSL_CERT_PATTERNS.any { it in msg }) return V_SSL_CERT
        if (SSL_TRANSIENT_PATTERNS.any { it in msg }) return V_TIMEOUT
        if (SERVER_DISCONNECT_PATTERNS.any { it in msg }) return V_SERVER_ERROR
        return null
    }
}
