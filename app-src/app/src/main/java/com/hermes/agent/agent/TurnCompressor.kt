package com.hermes.agent.agent

import com.hermes.agent.providers.ChatMessageDto

/**
 * Compression Tier 1 — FINAL_PLAN Kadam 3.
 *
 * Asal roop: `agent/context_compressor*.py` / `hermes_core` ka chhota
 * compactor (notes/agent §2, notes/hermes_core §5) — par yaha sirf
 * **Tier 1, bina-kharche wala** hissa: purane tool results ka kaatna.
 * Model ko dobara bulakar saar banana (Tier 2) `Tier2Compressor.kt`
 * me hai — woh turn ke shuru me chalta hai, yeh loop ke andar.
 *
 * Niyam:
 * - System prompt kabhi nahi kat-ta — woh pehchan hai.
 * - Tier 2 ka saar message (SUMMARY_PREFIX se shuru) kabhi nahi
 *   kat-ta — woh hi toh poori purani baat ki jagah hai; use kaatna
 *   history khona hai.
 * - Aakhri `RECENT_KEEP` messages waise ke waise rehte hain.
 * - Usse purane tool messages ka content chhota nishan ban jata hai
 *   (nateeja gaya, sirf itna bacha ki auzaar chala tha).
 * - Usse purane lambi text wali messages ka sirf shuru bachta hai.
 * - Assistant ke purane tool calls (naam + id) bache rehte hain,
 *   taaki baat ka dhancha na toote — sirf unka text kat-ta hai.
 *
 * Trigger: andaza tokens (chars / 4) `MAX_CONTEXT_TOKENS` se upar ho,
 * ya messages `MAX_MESSAGES` se zyada hon.
 */
object TurnCompressor {

    /** Isse zyada andaza tokens ho toh Tier 1 chalega (~96k chars). */
    const val MAX_CONTEXT_TOKENS = 24_000

    /** Itne se zyada messages hon toh bhi Tier 1 chalega. */
    const val MAX_MESSAGES = 40

    /** Aakhri itne messages kabhi nahi kat-te. */
    private const val RECENT_KEEP = 12

    /** Kaate hue tool result ki jagah yeh nishan. */
    const val TRIMMED_TOOL_PLACEHOLDER = "[tool result kaata gaya — jagah bachane ke liye]"

    /** Kaate hue text ki shuruaat — itne chars bachte hain. */
    private const val TRIMMED_TEXT_KEEP_CHARS = 200

    /** Messages ka andaza token hisaab (chars / 4 — mota andaza). */
    fun estimateTokens(messages: List<ChatMessageDto>): Int {
        var chars = 0
        for (m in messages) {
            chars += m.content?.length ?: 0
            m.toolCalls?.forEach { chars += it.function.arguments.length + it.function.name.length }
        }
        return chars / 4
    }

    fun needsCompression(messages: List<ChatMessageDto>): Boolean =
        messages.size > MAX_MESSAGES || estimateTokens(messages) > MAX_CONTEXT_TOKENS

    /**
     * Tier 1 lagao. Kuch kaata ho toh `compressed = true` ke saath
     * nayi list lautegi; kaatne layak kuch na ho toh wahi list.
     */
    fun compressTier1(messages: List<ChatMessageDto>): CompressionResult {
        if (!needsCompression(messages)) return CompressionResult(messages, false)
        if (messages.size <= RECENT_KEEP + 1) {
            // Chhoti baat — kaatne layak purana hissa hi nahi hai.
            return CompressionResult(messages, false)
        }
        val cutAt = messages.size - RECENT_KEEP
        var trimmedAny = false
        val out = messages.mapIndexed { index, msg ->
            if (index >= cutAt || msg.role == "system" ||
                // Tier 2 ka saar — iski jagah poori purani baat hai.
                msg.content?.startsWith(Tier2Compressor.SUMMARY_PREFIX) == true
            ) {
                msg
            } else {
                when (msg.role) {
                    "tool" -> {
                        trimmedAny = true
                        msg.copy(content = TRIMMED_TOOL_PLACEHOLDER)
                    }
                    "assistant" -> {
                        // Tool calls ka dhancha bachao, text kaato.
                        val text = msg.content
                        if (!text.isNullOrBlank() && text.length > TRIMMED_TEXT_KEEP_CHARS) {
                            trimmedAny = true
                            msg.copy(content = text.take(TRIMMED_TEXT_KEEP_CHARS) + "… [kaata gaya]")
                        } else {
                            msg
                        }
                    }
                    else -> {
                        val text = msg.content
                        if (!text.isNullOrBlank() && text.length > TRIMMED_TEXT_KEEP_CHARS) {
                            trimmedAny = true
                            msg.copy(content = text.take(TRIMMED_TEXT_KEEP_CHARS) + "… [kaata gaya]")
                        } else {
                            msg
                        }
                    }
                }
            }
        }
        return CompressionResult(out, trimmedAny)
    }

    data class CompressionResult(
        val messages: List<ChatMessageDto>,
        val compressed: Boolean
    )
}
