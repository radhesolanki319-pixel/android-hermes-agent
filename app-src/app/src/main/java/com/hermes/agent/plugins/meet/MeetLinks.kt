package com.hermes.agent.plugins.meet

import java.util.Locale

/**
 * Google Meet link jaanch + chhote shuddh helpers — PARITY_LIST §12
 * (Google Meet bot).
 *
 * Asal roop: `plugins/google_meet/meet_bot.py` ke upar wale helpers —
 * `MEET_URL_RE` / `_is_safe_meet_url` / `_meeting_id_from_url` /
 * `_parse_duration` / `_looks_like_human_speaker`. Chaaron akshar-ba-akshar
 * port hain; koi Android badlav nahi (yeh shuddh tark hai).
 *
 * URL gate (plugin ki suraksha seema): sirf
 * `https://meet.google.com/` ke teen-hisse wale code, `/lookup/` id ya
 * `/new` — iske alawa har URL refuse. Calendar scanning / auto-dial
 * asal me bhi jaan-boojh kar NAHI hai; yaha bhi nahi hai.
 */

private val MEET_URL_REGEX = Regex(
    "^https://meet\\.google\\.com/([a-z0-9]{3,}-[a-z0-9]{3,}-[a-z0-9]{3,}|lookup/[^/?#]+|new)(?:[/?#].*)?$")

private val MEET_CODE_REGEX = Regex(
    "meet\\.google\\.com/([a-z0-9]{3,}-[a-z0-9]{3,}-[a-z0-9]{3,})")

/** Asal `_is_safe_meet_url` — strip karke poora regex match. */
fun isSafeMeetUrl(url: String?): Boolean =
    url != null && MEET_URL_REGEX.matches(url.trim())

/**
 * Asal `_meeting_id_from_url` — teen-hisse wala code; `/lookup/` aur
 * `/new` ke liye `meet-` + epoch seconds (asal `int(time.time())`).
 */
fun meetingIdFromUrl(url: String?, nowEpochSeconds: Long): String {
    val match = url?.let { MEET_CODE_REGEX.find(it) }
    return match?.groupValues?.get(1) ?: "meet-$nowEpochSeconds"
}

/**
 * Asal `_parse_duration` — `30m` / `2h` / `90s` / `90` (seconds) se
 * float seconds; khaali ya galat roop par null (asal None).
 */
fun parseDurationSeconds(raw: String?): Double? {
    if (raw.isNullOrEmpty()) return null
    val s = raw.trim().lowercase(Locale.ROOT)
    if (s.isEmpty()) return null
    val multiplier = when (s.last()) {
        'h' -> 3600.0
        'm' -> 60.0
        's' -> 1.0
        else -> null
    }
    return try {
        if (multiplier != null) s.dropLast(1).toDouble() * multiplier else s.toDouble()
    } catch (e: NumberFormatException) {
        null
    }
}

/**
 * Asal `_looks_like_human_speaker` — caption ka speaker shayad asal
 * insaan hai (hamari apni goonj nahi). Meet hamare nakli mic ki awaaz
 * ko bot ke naam se jodta hai; khaali / `unknown` / `you` / bot ka
 * apna naam — barge-in nahi.
 */
fun looksLikeHumanSpeaker(speaker: String, botGuestName: String): Boolean {
    if (speaker.isBlank()) return false
    val normalized = speaker.trim().lowercase(Locale.ROOT)
    return normalized !in setOf("unknown", "you", botGuestName.trim().lowercase(Locale.ROOT))
}

/**
 * Python ke `repr(str)` jaisa roop — asal error sandeshon me URL /
 * mode / node naam `{value!r}` se aate hain, isliye wahi roop yaha
 * bhi rakha hai taaki sandesh akshar-ba-akshar milein.
 */
fun pyRepr(value: String): String {
    val quote = if (value.contains('\'') && !value.contains('"')) '"' else '\''
    val sb = StringBuilder()
    sb.append(quote)
    for (ch in value) {
        when {
            ch == quote || ch == '\\' -> sb.append('\\').append(ch)
            ch == '\n' -> sb.append("\\n")
            ch == '\r' -> sb.append("\\r")
            ch == '\t' -> sb.append("\\t")
            ch.code < 0x20 -> sb.append(String.format(Locale.ROOT, "\\x%02x", ch.code))
            else -> sb.append(ch)
        }
    }
    sb.append(quote)
    return sb.toString()
}
