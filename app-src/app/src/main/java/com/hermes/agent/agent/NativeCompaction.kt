package com.hermes.agent.agent

import java.net.URI

/**
 * Native compaction — provider ka apna server-side compaction
 * (PARITY_LIST §1; asal `agent/native_compaction.py` ka port).
 *
 * Asal me yeh OpenAI Responses API ka `context_management` field hai:
 * `[{"type": "compaction", "compact_threshold": N}]` bhejne par server
 * khud purana context saar me badal deta hai, jab input N tokens se
 * upar jaye. Sirf kuch raasto par chalta hai — gpt-5.6 seedha
 * api.openai.com par (ya provider `openai`, bina base_url), aur
 * gpt-6-astra official Codex OAuth par. Baaki har route/model par
 * `contextManagement()` null lautata hai aur request waisi ki waisi
 * rehti hai (chat-completions raaste par yeh field hoti hi nahi —
 * isliye aaj ke chat-completions turn me yeh kabhi nahi lagta).
 *
 * Gate (asal kram se, har request par dobara jaanche jate hain):
 * 1. Capability resolve hui ho aur false na ho (model switch ke
 *    baad bhi resolved-false waisa ka waisa rehta hai).
 * 2. Opt-in on ho (`codex_responses_native`, default BAND — asal
 *    config jaisa) aur compression enabled ho.
 * 3. Checkpoint-gated compressor authoritative ho toh native band
 *    (server-side compaction lossy boundary hai, usse pehle koi
 *    pre-compress checkpoint nahi chal sakta).
 * 4. xAI/GitHub Responses raaste par nahi, aur model eligible ho.
 * 5. Seedha OpenAI route ho (api.openai.com / Codex backend), ya
 *    trusted proxy capability ho.
 * 6. Threshold: local Tier 2 trigger se 8,192 neeche (server ko
 *    pehli koshish mile), ya user ka diya threshold (clamp hokar),
 *    ya 200,000 default.
 *
 * Server `context_management` ko structured tareeke se mana kare
 * (400 + field ka naam + rejection wale shabd) toh ek baar recovery:
 * field hatakar dobara bhejo aur session ke liye native band kar do
 * (`NativeCompactionSession.onProviderError`) — 5xx jaisi transient
 * galti par native kabhi downgrade nahi hota.
 *
 * Checkpoint ke baad ka input (`prunePreCheckpointItems`): server
 * replayed `compaction` item se pehle ka input gira deta hai, isliye
 * asal user messages (64k token budget, boundary par head-truncate)
 * aur local saar (32k budget, poora hi rahe ya bilkul na rahe,
 * duplicate kabhi nahi) dobara jod kar bheje jate hain — warna user
 * ke sawaal chup-chaap mit jate hain. `mergeInterimReasoningItems`
 * continuation ke beech checkpoint ko bachata hai.
 *
 * Items `Map<String, Any?>` (JSON jaisi Responses items) hain —
 * Responses adapter (§1 Codex Responses wala hissa) aakar apne
 * decoded JSON maps yahi se guzarega. Saar ki pehchan asal
 * `is_compaction_summary_message` jaisi hai: `_compressed_summary`
 * metadata, ya content jo `Tier2Compressor.SUMMARY_PREFIX` (asal ka
 * current prefix, byte-barabar) / legacy prefix se shuru ho, ya
 * merged delimiter ke baad wahi prefix ho. Asal ke byte-pinned
 * HISTORICAL prefixes yaha NAHI hain — app ki sessions me woh kabhi
 * nahi bante (purani Python sessions ka migration §2 ka alag hissa hai).
 *
 * Micro-compaction (`agent/micro_compaction.py` — turn ke baad chhote
 * saar + defrag) iska alag hissa hai; woh PARITY_LIST me alag 🔨
 * line hai, yaha nahi bana.
 */
object NativeCompaction {

    /** Native threshold local trigger se itna neeche, taaki server ko pehli koshish mile. */
    const val LOCAL_TRIGGER_SAFETY_MARGIN = 8_192

    /** Automatic mode me local trigger na ho toh yeh threshold. */
    const val DEFAULT_COMPACT_THRESHOLD = 200_000

    /** Checkpoint ke paar bachaye jaane wale user messages ka token budget (asal Codex CLI jaisa). */
    const val RETAINED_USER_MESSAGE_TOKEN_BUDGET = 64_000

    /** Checkpoint ke paar bachaye jaane wale saar ka token budget. */
    const val RETAINED_SUMMARY_TOKEN_BUDGET = 32_000

    /** Substring match — dated snapshots aur variants (gpt-5.6-mini) bhi eligible rahte hain. */
    private const val ELIGIBLE_MODEL_MARKER = "gpt-5.6"

    /** Astra slugs (asal `reasoning_effort.py` ka `ASTRA_MODEL_IDS`). */
    val ASTRA_MODEL_IDS: Set<String> = setOf("gpt-6-astra", "gpt-6-astra-900k")

    /** Saar wale message par asal ka metadata nishan (asal `COMPRESSED_SUMMARY_METADATA_KEY`). */
    const val COMPRESSED_SUMMARY_METADATA_KEY = "_compressed_summary"

    /** Purana saar prefix (asal `LEGACY_SUMMARY_PREFIX`). */
    const val LEGACY_SUMMARY_PREFIX = "[CONTEXT SUMMARY]:"

    /** Merged saar me pehle wale hisse ke baad ka delimiter (asal `_MERGED_SUMMARY_DELIMITER`). */
    const val MERGED_SUMMARY_DELIMITER =
        "[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]"

    /** Asal `model_metadata.py` ka `CHARS_PER_TOKEN` (rough estimate: 4 chars ≈ 1 token). */
    private const val CHARS_PER_TOKEN = 4

    /** Rejection wale shabd — inme se ek + field ka naam + 400 = structured rejection. */
    private val REJECTION_MARKERS = listOf(
        "unknown", "unsupported", "invalid", "unexpected", "not permitted",
        "not allowed", "unrecognized", "extra field", "no such", "bad request",
        "not supported"
    )

    // ------------------------------------------------------------------
    // Eligibility
    // ------------------------------------------------------------------

    /** `gpt-6-astra` ya uska `-900k` picker alias, `vendor/` prefix ho toh bhi. */
    fun isAstraModel(model: String?): Boolean {
        val bare = (model ?: "").trim().lowercase().substringAfterLast("/")
        return bare in ASTRA_MODEL_IDS
    }

    /** OpenAI ka Codex endpoint — custom proxy se match nahi karta (asal `is_official_codex_base_url`). */
    fun isOfficialCodexBaseUrl(baseUrl: String?): Boolean {
        if (baseUrl.isNullOrBlank()) return false
        return try {
            val parsed = URI(baseUrl)
            val path = (parsed.path ?: "").trimEnd('/')
            parsed.scheme == "https" &&
                (parsed.host ?: "").lowercase() == "chatgpt.com" &&
                (parsed.port == -1 || parsed.port == 443) &&
                (path == "/backend-api/codex" || path.startsWith("/backend-api/codex/"))
        } catch (_: Exception) {
            false
        }
    }

    /** Seedha OpenAI route — api.openai.com ya ChatGPT Codex backend, aur kuch nahi. */
    fun isDirectOpenAiRoute(baseUrl: String?, isCodexBackend: Boolean = false): Boolean {
        if (isCodexBackend) return true
        if (baseUrl.isNullOrBlank()) return false
        return try {
            (URI(baseUrl).host ?: "").lowercase() == "api.openai.com"
        } catch (_: Exception) {
            false
        }
    }

    /** Model native compaction ke layak hai ya nahi (route se pehle ki jaanch). */
    fun isNativeCompactionModel(
        model: String?,
        provider: String? = null,
        baseUrl: String? = null
    ): Boolean {
        return ELIGIBLE_MODEL_MARKER in (model ?: "").lowercase() || (
            isAstraModel(model) &&
                (provider ?: "").trim().lowercase() == "openai-codex" &&
                isOfficialCodexBaseUrl(baseUrl)
            )
    }

    /**
     * Ek runtime destination ke liye capability resolve karo. Resolved
     * `false`, unresolved (null) se alag hai — false model switch ke
     * baad bhi waisa ka waisa rehta hai (asal `resolve_native_compaction_capabilities`).
     */
    fun resolveNativeCompactionCapability(
        model: String?,
        baseUrl: String?,
        provider: String? = null,
        isCodexBackend: Boolean = false
    ): Boolean {
        val directDefault = (provider ?: "").trim().lowercase() == "openai" && baseUrl.isNullOrEmpty()
        return isNativeCompactionModel(model, provider = provider, baseUrl = baseUrl) &&
            (directDefault || isDirectOpenAiRoute(baseUrl, isCodexBackend = isCodexBackend))
    }

    // ------------------------------------------------------------------
    // Threshold
    // ------------------------------------------------------------------

    /**
     * Automatic mode ya explicit native threshold resolve karo.
     *
     * Na diya / galat ho toh local compressor trigger se safety margin
     * neeche; explicit positive integer absolute hai, bas itna clamp
     * hota hai ki native pehle fire kare (asal `resolve_compact_threshold`).
     */
    fun resolveCompactThreshold(
        configuredThreshold: Int?,
        localTriggerTokens: Int? = null
    ): Int {
        val local = if (localTriggerTokens != null && localTriggerTokens > 0) localTriggerTokens else null
        val upper = local?.let {
            maxOf(
                1_024,
                if (it > LOCAL_TRIGGER_SAFETY_MARGIN) it - LOCAL_TRIGGER_SAFETY_MARGIN
                else (it * 0.8).toInt()
            )
        }
        val configured = if (configuredThreshold != null && configuredThreshold > 0) configuredThreshold else null
        if (configured == null) return upper ?: DEFAULT_COMPACT_THRESHOLD
        if (upper == null) return configured
        return maxOf(1_024, minOf(configured, upper))
    }

    // ------------------------------------------------------------------
    // Per-request gate
    // ------------------------------------------------------------------

    /**
     * Native compaction ki config (asal `compression.codex_responses_*`).
     *
     * `nativeEnabled` opt-in hai, default BAND — asal config jaisa
     * (`codex_responses_native` default false). `configuredThreshold`
     * user ka diya threshold hai (null = automatic). Koi model/provider
     * default yaha nahi — woh har request par alag se aate hain.
     */
    data class NativeCompactionConfig(
        val nativeEnabled: Boolean = false,
        val configuredThreshold: Int? = null,
        val compressionEnabled: Boolean = true,
        val checkpointRequired: Boolean = false
    )

    /**
     * Is request ke liye `context_management` payload, ya null ("mat bhejo").
     * Har gate har request par dobara jaancha jata hai — beech me model
     * badle ya kill switch lage toh agle call par asar hota hai.
     *
     * `capabilityResolved`: session ki resolved capability — `false`
     * (resolved) hone par null; `null` (unresolved) hone par baaki gate
     * chalte hain (asal me capabilities dict na hona).
     */
    fun contextManagement(
        config: NativeCompactionConfig,
        model: String?,
        provider: String?,
        baseUrl: String?,
        isCodexBackend: Boolean = false,
        isXaiResponses: Boolean = false,
        isGithubResponses: Boolean = false,
        capabilityResolved: Boolean? = null,
        trustedProxy: Boolean = false,
        localTriggerTokens: Int = Tier2Compressor.TIER2_TRIGGER_TOKENS,
        sessionDisabled: Boolean = false
    ): List<Map<String, Any>>? {
        if (capabilityResolved == false) return null
        if (sessionDisabled) return null
        if (!config.nativeEnabled || !config.compressionEnabled) return null
        // Checkpoint-gated compressor authoritative hai — server-side
        // compaction usse pehle chal kar checkpoint ko bekaar kar dega.
        if (config.checkpointRequired) return null
        if (isXaiResponses || isGithubResponses) return null
        if (!isNativeCompactionModel(model, provider = provider, baseUrl = baseUrl)) return null
        if (!trustedProxy && !isDirectOpenAiRoute(baseUrl, isCodexBackend = isCodexBackend)) return null
        val threshold = resolveCompactThreshold(config.configuredThreshold, localTriggerTokens)
        return listOf(mapOf("type" to "compaction", "compact_threshold" to threshold))
    }

    // ------------------------------------------------------------------
    // Rejection (one-shot recovery)
    // ------------------------------------------------------------------

    /**
     * Provider ki galti `context_management` ki STRUCTURED rejection hai
     * ya nahi. Sirf tab true jab status 400 ho (ya unknown ho) AUR galti
     * me field ka naam (`context_management` / `compact_threshold`) ke
     * saath rejection wale shabd hon — 5xx jaisi transient galti jo
     * request ko sirf echo karti hai, native ko downgrade NAHI karti.
     */
    fun isNativeCompactionRejection(error: String?, statusCode: Int? = null): Boolean {
        val text = (error ?: "").lowercase()
        if ("context_management" !in text && "compact_threshold" !in text) return false
        if (statusCode != null && statusCode != 400) return false
        return REJECTION_MARKERS.any { it in text }
    }

    // ------------------------------------------------------------------
    // Checkpoints (compaction item ke aas-paas ka input)
    // ------------------------------------------------------------------

    /** Responses item `compaction` checkpoint hai ya nahi. */
    fun isCompactionItem(item: Map<String, Any?>?): Boolean =
        item != null && item["type"] == "compaction"

    /** Sidecar me replayable compaction checkpoint hai ya nahi (encrypted content wala). */
    fun hasCompactionCheckpoint(items: List<Map<String, Any?>>?): Boolean {
        if (items == null) return false
        return items.any { item ->
            isCompactionItem(item) &&
                (item["encrypted_content"] as? String)?.isNotBlank() == true
        }
    }

    /**
     * Continuation ke beech `codex_reasoning_items` merge karo — pehle
     * wale response ka checkpoint naye wale me dobara nahi aata, isliye
     * blind overwrite use mita dega. Naye items me apna checkpoint ho
     * toh wahi jeet-ta hai (asal `merge_interim_reasoning_items`).
     */
    fun mergeInterimReasoningItems(
        priorItems: List<Map<String, Any?>>?,
        newItems: List<Map<String, Any?>>?
    ): List<Map<String, Any?>> {
        val prior = priorItems ?: emptyList()
        val keptCheckpoints = prior.filter { isCompactionItem(it) }
        val newList = newItems ?: emptyList()
        if (hasCompactionCheckpoint(newList) || keptCheckpoints.isEmpty()) return newList
        return keptCheckpoints + newList
    }

    // ------------------------------------------------------------------
    // Token estimate (asal `model_metadata.estimate_tokens_rough`)
    // ------------------------------------------------------------------

    /**
     * Rough token estimate: CJK/Hangul/Kana codepoint ~1 token; baaki
     * ceil(UTF-8 bytes / 4). ASCII hamesha O(1) fast path. Kotlin me
     * `String` UTF-16 hai — astral chars (emoji) ke liye index code
     * point se nahi, UTF-16 unit se gine jate hain; yeh estimate hai,
     * exact count nahi.
     */
    fun estimateTokensRough(text: String): Int {
        if (text.isEmpty()) return 0
        if (text.all { it.code < 128 }) return (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
        var dense = 0
        val stripped = StringBuilder()
        for (ch in text) {
            if (isCjkDense(ch)) dense++ else stripped.append(ch)
        }
        val strippedBytes = stripped.toString().toByteArray(Charsets.UTF_8).size
        return dense + (strippedBytes + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
    }

    private fun isCjkDense(ch: Char): Boolean {
        val code = ch.code
        return code in 0x1100..0x11FF || code in 0x2E80..0x9FFF ||
            code in 0xA960..0xA97F || code in 0xAC00..0xD7AF ||
            code in 0xF900..0xFAFF || code in 0xFF00..0xFFEF
    }

    // ------------------------------------------------------------------
    // Summary ki pehchan (asal `is_compaction_summary_message`)
    // ------------------------------------------------------------------

    /** Content compaction-summary handoff hai ya nahi — "standalone" (poora message) ya "merged" ya null. */
    fun classifySummaryContent(content: Any?): String? {
        val text = flattenMessageText(content).trimStart()
        if (MERGED_SUMMARY_DELIMITER in text) {
            val after = text.substringAfter(MERGED_SUMMARY_DELIMITER).trimStart()
            return if (startsWithSummaryPrefix(after)) "merged" else null
        }
        return if (startsWithSummaryPrefix(text)) "standalone" else null
    }

    /** Message compaction-summary handoff hai ya nahi (metadata ya content se). */
    fun isCompactionSummaryMessage(message: Map<String, Any?>?): Boolean {
        if (message == null) return false
        if (isTruthy(message[COMPRESSED_SUMMARY_METADATA_KEY])) return true
        return classifySummaryContent(message["content"]) != null
    }

    private fun startsWithSummaryPrefix(text: String): Boolean =
        text.startsWith(Tier2Compressor.SUMMARY_PREFIX) || text.startsWith(LEGACY_SUMMARY_PREFIX)

    private fun isTruthy(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is String -> value.isNotEmpty()
        is Number -> value.toDouble() != 0.0
        else -> true
    }

    // ------------------------------------------------------------------
    // Responses item se text (asal `native_compaction` ke helpers)
    // ------------------------------------------------------------------

    /** Responses item se naapne layak text (string / multipart / metadata), ya null. */
    fun extractItemText(item: Map<String, Any?>?): String? {
        if (item == null) return null
        var content: Any? = item["content"]
        if (content == null && "output_text" in item) content = item["output_text"]
        if (content is String) return content.ifBlank { null }
        if (content !is List<*>) return null
        val parts = mutableListOf<String>()
        for (part in content) {
            val candidates: List<Any?> = if (part is Map<*, *>) {
                val meta = part["metadata"] as? Map<*, *>
                listOf(
                    firstTruthy(part["text"], part["input_text"], part["output_text"]),
                    meta?.get("text")
                )
            } else {
                listOf(part)
            }
            for (candidate in candidates) {
                if (candidate is String && candidate.isNotBlank()) parts.add(candidate.trim())
            }
        }
        val text = parts.joinToString(" ")
        return text.ifBlank { null }
    }

    private fun firstTruthy(vararg values: Any?): Any? =
        values.firstOrNull { it != null && it != "" && it != false }

    /** Sirf adapter-owned text-only shape (`input_text` parts) ka cost, ya null. */
    fun inputTextPartsCost(content: Any?): Int? {
        if (content !is List<*> || content.isEmpty()) return null
        if (!content.all { part ->
                part is Map<*, *> && part["type"] == "input_text" && part["text"] is String
            }) return null
        return content.sumOf { estimateTokensRough((it as Map<*, *>)["text"] as String) }
    }

    /** Validated `input_text` parts ka head — metadata bina flatten kiye (asal `_truncate_input_text_parts`). */
    fun truncateInputTextParts(
        content: List<Map<String, Any?>>,
        budget: Int
    ): List<Map<String, Any?>> {
        val head = mutableListOf<Map<String, Any?>>()
        var remaining = budget
        for (part in content) {
            val text = part["text"] as? String ?: continue
            val cost = estimateTokensRough(text)
            if (cost > remaining) {
                val kept = headWithinBudget(text, remaining)
                if (kept.isNotEmpty()) head.add(part + ("text" to kept))
                break
            }
            head.add(part)
            remaining -= cost
        }
        return head
    }

    /** Text ka sabse lamba prefix jo budget me ho (CJK ke liye binary search — asal `_head_within_budget`). */
    fun headWithinBudget(text: String, budget: Int): String {
        val head = text.take(maxOf(0, budget) * CHARS_PER_TOKEN)
        if (head.all { it.code < 128 }) return head
        var lo = 0
        var hi = head.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (estimateTokensRough(text.take(mid)) <= budget) lo = mid else hi = mid - 1
        }
        return text.take(lo)
    }

    /** Sirf tasveer wala user message — poora retain hota hai, 1 token ki keemat par. */
    fun hasRetainableImageContent(item: Map<String, Any?>?): Boolean {
        val content = item?.get("content") as? List<*> ?: return false
        return content.any { part ->
            part is Map<*, *> &&
                (part["type"] as? String)?.trim()?.lowercase() == "input_image" &&
                (part["image_url"] as? String)?.isNotBlank() == true
        }
    }

    /** Visible text — chat/Responses message content ke aam roop se (asal `flatten_message_text`). */
    fun flattenMessageText(content: Any?): String {
        if (content == null) return ""
        if (content is String) return content
        if (content is List<*>) {
            return content.map { textFromPart(it) }.filter { it.isNotEmpty() }.joinToString("\n")
        }
        val text = textFromPart(content)
        if (text.isNotEmpty()) return text
        return content.toString()
    }

    private fun textFromPart(part: Any?): String {
        if (part == null) return ""
        if (part is String) return part
        if (part !is Map<*, *>) return ""
        val type = (part["type"] as? String)?.trim()?.lowercase() ?: ""
        if (type in setOf("image", "image_url", "input_image", "audio", "input_audio")) return ""
        for (key in listOf("text", "content", "input_text", "output_text", "summary_text")) {
            val value = part[key]
            if (value is String) return value
        }
        return ""
    }

    // ------------------------------------------------------------------
    // Checkpoint ke paar retention (asal `prune_pre_checkpoint_items`)
    // ------------------------------------------------------------------

    /**
     * Responses input ko naye compaction checkpoint ke aas-paas dobara
     * banao: `[checkpoint run] + [retained user & summary (naye se
     * purana, budget ke andar)] + [checkpoint ke baad wala hissa]`.
     *
     * - Naye contiguous checkpoints ka run jeet-ta hai; kram waisa ka waisa.
     * - User messages verbatim, budget ke andar; boundary wala message
     *   head-truncate hota hai (string ya text-only parts); truncate na
     *   ho sakne wala boundary (text + image) purane sawaal ko aage nahi
     *   badhne deta — user budget wahi khatm.
     * - Saar poora hi rahe ya bilkul na rahe (kabhi slice nahi — framing
     *   kharab hoti hai), duplicate kabhi nahi.
     * - `itemSources` (items ke parallel — har item ka asal chat message):
     *   conversion lossy ho sakti hai (saar typed `function_call_output`
     *   me chhup jaye), isliye source khud summary-carrier ho toh use
     *   source se padh kar synthesized assistant message banaya jata hai.
     */
    fun prunePreCheckpointItems(
        items: List<Map<String, Any?>>,
        itemSources: List<Map<String, Any?>?>? = null,
        retainedUserTokenBudget: Int = RETAINED_USER_MESSAGE_TOKEN_BUDGET,
        retainedSummaryTokenBudget: Int = RETAINED_SUMMARY_TOKEN_BUDGET,
        enableSummaryRetention: Boolean = true
    ): List<Map<String, Any?>> {
        if (items.isEmpty()) return items
        val lastCp = items.indexOfLast { isCompactionItem(it) }
        if (lastCp == -1) return items
        var firstCp = lastCp
        while (firstCp > 0 && isCompactionItem(items[firstCp - 1])) firstCp--

        val pre = items.subList(0, firstCp)
        val hasSources = itemSources != null && itemSources.size == items.size
        val preSources: List<Map<String, Any?>?> =
            if (hasSources) itemSources!!.subList(0, firstCp) else List(pre.size) { null }

        val retainedReversed = mutableListOf<Map<String, Any?>>()
        var userRemaining = maxOf(0, retainedUserTokenBudget)
        var summaryRemaining = maxOf(0, retainedSummaryTokenBudget)
        val seenSummaryTexts = mutableSetOf<String>()

        fun retainSummary(text: String?, retainedItem: Map<String, Any?>) {
            if (text.isNullOrEmpty() || summaryRemaining <= 0 || text in seenSummaryTexts) return
            val cost = estimateTokensRough(text)
            if (cost <= summaryRemaining) {
                seenSummaryTexts.add(text)
                retainedReversed.add(retainedItem)
                summaryRemaining -= cost
            }
        }

        for (index in pre.indices.reversed()) {
            val item = pre[index]
            val source = preSources[index]
            // Source-based detection — lossy conversion ke paar dekhta hai.
            if (enableSummaryRetention && source != null && isCompactionSummaryMessage(source)) {
                val text = flattenMessageText(source["content"])
                val srcRole = source["role"] as? String
                retainSummary(
                    text.ifBlank { null },
                    mapOf(
                        "type" to "message",
                        "role" to if (srcRole == "user" || srcRole == "assistant") srcRole else "assistant",
                        "content" to text
                    )
                )
                continue
            }
            // Typed non-message items me role=user ya saar kabhi nahi hota.
            if ("type" in item && item["type"] != "message") continue
            val isSummary = enableSummaryRetention && isCompactionSummaryMessage(item)
            val isUser = item["role"] == "user"
            if (!isUser && !isSummary) continue
            var text = extractItemText(item)
            if (text == null) {
                if (!(isUser && hasRetainableImageContent(item))) continue
                text = ""
            }
            if (isSummary) {
                retainSummary(text, item)
            } else if (userRemaining > 0) {
                val content = item["content"]
                val partsCost = inputTextPartsCost(content)
                val cost = partsCost ?: estimateTokensRough(text)
                if (cost <= userRemaining) {
                    retainedReversed.add(item)
                    userRemaining -= cost
                } else {
                    var keep = false
                    var headContent: Any? = null
                    if (content is String) {
                        val head = headWithinBudget(content, userRemaining)
                        keep = head.isNotBlank()
                        if (keep) headContent = head
                    } else if (partsCost != null) {
                        @Suppress("UNCHECKED_CAST")
                        val head = truncateInputTextParts(content as List<Map<String, Any?>>, userRemaining)
                        keep = head.any { (it["text"] as? String)?.isNotBlank() == true }
                        if (keep) headContent = head
                    }
                    if (keep) {
                        retainedReversed.add(item + ("content" to headContent))
                    }
                    // Truncate na ho sakne wala boundary — purana sawaal
                    // naye oversized sawaal ki jagah nahi le sakta.
                    userRemaining = 0
                }
            }
        }

        return items.subList(firstCp, lastCp + 1) +
            retainedReversed.reversed() +
            items.subList(lastCp + 1, items.size)
    }
}

/**
 * Ek session ka native-compaction state (asal agent ke
 * `codex_responses_native_compaction` / `runtime_capabilities` attrs).
 *
 * - `config`: opt-in + threshold + checkpoint gate (default: band).
 * - `capabilitiesResolved`: route ki resolved capability — agent
 *   ise tab resolve kare jab model/provider/baseUrl chune (turn ke
 *   shuru me); resolved `false` model switch ke baad bhi rehta hai.
 * - `disabledForSession`: structured rejection ke baad ek baar retry
 *   ke liye band (asal one-shot recovery) — nayi session par reset.
 *
 * Responses adapter (§1 Codex Responses wala hissa) aakar har request
 * se pehle `resolveCapabilities` + `contextManagement` bulayega aur
 * provider error par `onProviderError`; chat-completions raaste par
 * `context_management` kabhi nahi bheja jata.
 */
class NativeCompactionSession(
    var config: NativeCompaction.NativeCompactionConfig = NativeCompaction.NativeCompactionConfig()
) {
    var capabilitiesResolved: Boolean? = null
        private set

    var disabledForSession: Boolean = false
        private set

    /** Route ki capability resolve karo (model/provider/baseUrl chunne par). */
    fun resolveCapabilities(
        model: String?,
        baseUrl: String?,
        provider: String? = null,
        isCodexBackend: Boolean = false
    ) {
        capabilitiesResolved = NativeCompaction.resolveNativeCompactionCapability(
            model = model, baseUrl = baseUrl, provider = provider, isCodexBackend = isCodexBackend
        )
    }

    /** Is request ka `context_management` payload, ya null. */
    fun contextManagement(
        model: String?,
        provider: String?,
        baseUrl: String?,
        isCodexBackend: Boolean = false,
        isXaiResponses: Boolean = false,
        isGithubResponses: Boolean = false,
        trustedProxy: Boolean = false,
        localTriggerTokens: Int = Tier2Compressor.TIER2_TRIGGER_TOKENS
    ): List<Map<String, Any>>? = NativeCompaction.contextManagement(
        config = config,
        model = model,
        provider = provider,
        baseUrl = baseUrl,
        isCodexBackend = isCodexBackend,
        isXaiResponses = isXaiResponses,
        isGithubResponses = isGithubResponses,
        capabilityResolved = capabilitiesResolved,
        trustedProxy = trustedProxy,
        localTriggerTokens = localTriggerTokens,
        sessionDisabled = disabledForSession
    )

    /**
     * Provider error ke baad bulana. Structured rejection ho toh
     * session ke liye native band ho jata hai aur `true` milta hai —
     * caller ek baar bina `context_management` ke retry kare. Baaki
     * galti par `false` (native chalu rehta hai).
     */
    fun onProviderError(error: String?, statusCode: Int? = null): Boolean {
        if (!NativeCompaction.isNativeCompactionRejection(error, statusCode)) return false
        disabledForSession = true
        return true
    }

    /** Nayi session — rejection wala disable hat jata hai. */
    fun resetSession() {
        disabledForSession = false
        capabilitiesResolved = null
    }
}
