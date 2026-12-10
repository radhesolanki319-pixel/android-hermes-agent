package com.hermes.agent.voice

/**
 * Voice-mode ke pure-text helpers — PARITY_LIST §11 "Voice mode" (hissa).
 *
 * Asal roop: `tools/voice_mode_transcript.py` (koi audio dependency
 * nahi — sirf text). Yahi 3 cheezein:
 * 1. Whisper hallucination filter — khaamoshi par Whisper aksar
 *    "thank you" / "subscribe" jaisi cheezein suna deta hai.
 * 2. Voice stop phrases — bola hua "stop" voice chat khatm karta
 *    hai (sirf poora utterance barabar ho to).
 * 3. TTS self-echo guard — apni hi awaaz wapas mic me aakar
 *    dobara transcribe na ho (similarity se pehchanna jata hai).
 */

/** Whisper khaamoshi par aam taur par ye sunata hai (asal set). */
val WHISPER_HALLUCINATIONS: Set<String> = setOf(
    "thank you", "thanks for watching", "subscribe to my channel", "like and subscribe",
    "please subscribe", "thank you for watching", "bye", "you", "the end",
    // Gair-angrezi hallucinations (khaamoshi par aam)
    "продолжение следует", "sous-titres", "sous-titres réalisés par la communauté d'amara.org",
    "sottotitoli creati dalla comunità amara.org", "untertitel von stephanie geiges",
    "amara.org", "www.mooji.org", "ご視聴ありがとうございました"
)

/** Dohraaye hue hallucinations ("Thank you. Thank you. Thank you."). */
private val HALLUCINATION_REPEAT_RE =
    Regex("^(?:thank you|thanks|bye|you|ok|okay|the end|[.\\s,!])+\$", RegexOption.IGNORE_CASE)

/**
 * Kya transcript Whisper hallucination hai (khaamoshi par suna gaya)?
 * Asal `is_whisper_hallucination` — khaali bhi hallucination hai.
 */
fun isWhisperHallucination(transcript: String): Boolean {
    val cleaned = transcript.trim().lowercase()
    if (cleaned.isEmpty()) return true
    if (cleaned.trimEnd('.', '!') in WHISPER_HALLUCINATIONS) return true
    return HALLUCINATION_REPEAT_RE.matches(cleaned)
}

/** Default stop phrases — asal `DEFAULT_VOICE_STOP_PHRASES` ("stop"). */
val DEFAULT_VOICE_STOP_PHRASES: List<String> = listOf("stop")

/**
 * Config se stop phrases nikalo — asal `_load_voice_stop_phrases`:
 * string ho to ek item, list ho to saaf karke, kharab shape ho to
 * default. Khali list ka matlab feature band hai.
 */
fun loadVoiceStopPhrases(raw: Any?): List<String> {
    if (raw == null) return DEFAULT_VOICE_STOP_PHRASES
    val items: List<Any?> = when (raw) {
        is String -> listOf(raw)
        is List<*> -> raw
        else -> return DEFAULT_VOICE_STOP_PHRASES
    }
    return items.mapNotNull {
        when (it) {
            is String -> it.trim().lowercase().takeIf { s -> s.isNotEmpty() }
            is Number -> it.toString().trim().lowercase().takeIf { s -> s.isNotEmpty() }
            else -> null
        }
    }
}

/**
 * Kya transcript EXACTLY ek stop phrase hai? Asal `is_voice_stop_phrase`
 * jaan-boojh kar sakht hai: poora utterance — lowercase, aas-paas
 * ki punctuation hatakar — phrase ke barabar hona chahiye, taaki
 * "stop doing that and try again" agent tak pahunche.
 */
fun isVoiceStopPhrase(transcript: String, stopPhrases: List<String> = DEFAULT_VOICE_STOP_PHRASES): Boolean {
    val cleaned = transcript.trim().lowercase().trim('.', ',', '!', '?', ';', ':', ' ', '\t', '\n', '"', '\'')
    if (cleaned.isEmpty()) return false
    return cleaned in stopPhrases.map { it.lowercase() }
}

/** Pehli stop phrase se hint line ("/voice status" jaisi jagah). */
fun voiceStopHint(stopPhrases: List<String> = DEFAULT_VOICE_STOP_PHRASES): String {
    val first = stopPhrases.firstOrNull() ?: return ""
    return "Bolo \"$first\" — voice chat band ho jayega."
}

/**
 * TTS self-echo guard — asal `tools/voice_mode_transcript.py` ka
 * similarity ratio: playback ke dauraan aaya transcript agar abhi
 * boli gayi text se bahut milta hai, to woh apni hi awaaz ka echo
 * hai (full-duplex listener me echo cancellation nahi hota).
 * Asal threshold: difflib SequenceMatcher ratio; yahan wahi
 * hisaab (edit-distance based) — 0.0..1.0.
 */
fun ttsEchoSimilarity(spoken: String, transcript: String): Double {
    val a = spoken.trim().lowercase()
    val b = transcript.trim().lowercase()
    if (a.isEmpty() || b.isEmpty()) return 0.0
    if (a == b) return 1.0
    val distance = levenshtein(a, b)
    val maxLen = maxOf(a.length, b.length)
    return 1.0 - distance.toDouble() / maxLen
}

/** Kya transcript apni hi TTS ka echo lagta hai? Asal threshold 0.8. */
fun isTtsSelfEcho(spoken: String, transcript: String, threshold: Double = 0.8): Boolean =
    ttsEchoSimilarity(spoken, transcript) >= threshold

/** Chhota Levenshtein distance (similarity ke liye). */
internal fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var prev = IntArray(b.length + 1) { it }
    var curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        curr[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
        }
        val tmp = prev; prev = curr; curr = tmp
    }
    return prev[b.length]
}
