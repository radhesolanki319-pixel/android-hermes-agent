package com.hermes.agent.plugins.platforms

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.security.MessageDigest

// Baaki 17 plugin adapters ke liye saajha neev — asal
// `gateway/platforms/base.py` + `plugins/platforms/*` ke woh chhote
// tukde jo har adapter me ek jaise hain. Har adapter ka apna
// Config/InboundEvent/Adapter class apni directory me hai; yaha sirf
// woh cheezein hain jo do ya zyada adapters istemal karte hain.
//
// Android form ka niyam (sab adapters par ek jaisa):
//  - Webhook wale adapter phone par sunne wala socket NAHI kholte —
//    `handleWebhook*` entry point gateway route se judta hai (Telegram
//    precedent); HermesApp wiring pending hai.
//  - Polling/long-poll wale adapter foreground service ke andar chalte
//    hain; WorkManager long-poll ke liye sahi nahi (15-min floor, doze).
//  - Token/secret kabhi code me nahi — sirf user-saved config/Keystore se.

/** Saajha JSON parser — asal Python `json.loads` jaisa lenient. */
val PlatformJson: Json = Json { ignoreUnknownKeys = true; isLenient = true }

/** Adapter haal — gateway ko dikhta hai (Telegram/WhatsApp jaisa). */
enum class PlatformConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/** Ek HTTP call ka natija — kamyab body ya typed galti. */
sealed class PlatformHttpResult {
    data class Ok(val status: Int, val body: String) : PlatformHttpResult()
    data class Error(val status: Int, val message: String) : PlatformHttpResult()
    val isOk: Boolean get() = this is Ok && status < 300
    fun jsonObjectOrNull(): JsonObject? = (this as? Ok)?.let {
        runCatching { PlatformJson.parseToJsonElement(it.body) as? JsonObject }.getOrNull()
    }
}

/** Default OkHttp client — asal httpx/aiohttp session jaisa. */
fun defaultPlatformHttpClient(connectSeconds: Long = 30, readSeconds: Long = 30): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(connectSeconds, TimeUnit.SECONDS)
        .readTimeout(readSeconds, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** POST JSON — asal `httpx.post(json=...)` ka roop. */
suspend fun platformPostJson(
    http: OkHttpClient,
    url: String,
    body: String,
    headers: Map<String, String> = emptyMap()
): PlatformHttpResult = withContext(Dispatchers.IO) {
    try {
        val req = Request.Builder().url(url).post(body.toRequestBody(JSON_MEDIA_TYPE)).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.isSuccessful) PlatformHttpResult.Ok(resp.code, text)
            else PlatformHttpResult.Error(resp.code, text.take(500).ifEmpty { "HTTP ${resp.code}" })
        }
    } catch (e: Exception) {
        PlatformHttpResult.Error(0, e.message ?: e.javaClass.simpleName)
    }
}

/** GET — asal `httpx.get` ka roop. */
suspend fun platformGet(
    http: OkHttpClient,
    url: String,
    headers: Map<String, String> = emptyMap()
): PlatformHttpResult = withContext(Dispatchers.IO) {
    try {
        val req = Request.Builder().url(url).get().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.isSuccessful) PlatformHttpResult.Ok(resp.code, text)
            else PlatformHttpResult.Error(resp.code, text.take(500).ifEmpty { "HTTP ${resp.code}" })
        }
    } catch (e: Exception) {
        PlatformHttpResult.Error(0, e.message ?: e.javaClass.simpleName)
    }
}

/**
 * Message dedup — asal `MessageDeduplicator(max_size, ttl_seconds)` ka
 * roop. Sabse purana hata kar cap rakhta hai; TTL ho toh purane
 * entries waqt par khatm hote hain.
 */
class PlatformDedup(private val maxSize: Int = 1000, private val ttlSeconds: Long = 0) {
    private val seen = LinkedHashMap<String, Long>()
    @Synchronized fun remember(key: String): Boolean {
        val now = System.currentTimeMillis()
        if (ttlSeconds > 0) {
            val cutoff = now - ttlSeconds * 1000
            seen.entries.removeIf { it.value < cutoff }
        }
        if (seen.containsKey(key)) return false
        seen[key] = now
        while (seen.size > maxSize) {
            val first = seen.keys.firstOrNull() ?: break
            seen.remove(first)
        }
        return true
    }
    @Synchronized fun contains(key: String): Boolean = seen.containsKey(key)
}

/** HMAC-SHA256 hex — asal `hmac.new(secret, body, sha256).hexdigest()`. */
fun hmacSha256Hex(secret: ByteArray, data: ByteArray): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret, "HmacSHA256"))
    return mac.doFinal(data).joinToString("") { "%02x".format(it) }
}

/** HMAC-SHA256 base64 — asal LINE signature jaisa. */
fun hmacSha256Base64(secret: ByteArray, data: ByteArray): String =
    Base64.getEncoder().withoutPadding().encodeToString(
        Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(secret, "HmacSHA256"))
        }.doFinal(data)
    )

/** HMAC-SHA1 base64 — asal Twilio signature jaisa. */
fun hmacSha1Base64(secret: ByteArray, data: ByteArray): String =
    Base64.getEncoder().encodeToString(
        Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(secret, "HmacSHA1"))
        }.doFinal(data)
    )

/** SHA-256 hex — asal token fingerprint / platform lock jaisa. */
fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

/** Constant-time compare — asal `hmac.compare_digest` ka roop. */
fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

/**
 * Text ko tukdon me kaatna — asal `truncate_message` + `send_chunks`
 * jaisa: pehle newline break, phir space break, aakhir me hard cut.
 * Har tukda `maxChars` se bada nahi hota.
 */
fun splitTextChunks(text: String, maxChars: Int): List<String> {
    if (text.length <= maxChars) return listOf(text)
    val out = mutableListOf<String>()
    var rest = text
    while (rest.length > maxChars) {
        val cut = rest.substring(0, maxChars)
        val nl = cut.lastIndexOf("\n\n").takeIf { it > maxChars / 2 }
            ?: cut.lastIndexOf('\n').takeIf { it > maxChars / 2 }
            ?: cut.lastIndexOf(' ').takeIf { it > maxChars / 3 }
            ?: maxChars
        out.add(rest.substring(0, nl).trimEnd())
        rest = rest.substring(nl).trimStart()
        if (rest.isEmpty()) break
    }
    if (rest.isNotEmpty()) out.add(rest)
    return out.ifEmpty { listOf("") }
}

/** Markdown hatana — asal `strip_markdown` jaisa (SMS/IRC ke liye). */
fun stripMarkdownBasic(text: String): String {
    var out = text
    out = out.replace(Regex("```[a-zA-Z]*\n?"), "").replace("```", "")
    out = out.replace(Regex("!\\[([^\\]]*)\\]\\(([^)]+)\\)"), "$2")
    out = out.replace(Regex("\\[([^\\]]*)\\]\\(([^)]+)\\)"), "$1 ($2)")
    out = out.replace(Regex("(\\*\\*|__)(.*?)\\1"), "$2")
    out = out.replace(Regex("(\\*|_)(.*?)\\1"), "$2")
    out = out.replace(Regex("`([^`]*)`"), "$1")
    out = out.replace(Regex("^#{1,6}\\s+", RegexOption.MULTILINE), "")
    out = out.replace(Regex("\n{3,}"), "\n\n")
    return out
}

/** CSV ya list se set — asal `_csv_set` jaisa. */
fun csvToSet(raw: Any?): Set<String> = when (raw) {
    null -> emptySet()
    is Collection<*> -> raw.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }.toSet()
    is String -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    else -> setOf(raw.toString())
}

/** Env truthy — asal `_truthy_env` jaisa: 1/true/yes/on. */
fun truthyValue(raw: String?): Boolean =
    raw?.trim()?.lowercase() in setOf("1", "true", "yes", "on")

/** Asal `extra` map se config — HermesApp `platforms.<name>` section. */
fun extraBool(extra: Map<String, Any?>, key: String, default: Boolean): Boolean =
    (extra[key] as? Boolean) ?: (extra[key]?.toString()?.toBooleanStrictOrNull() ?: default)

fun extraString(extra: Map<String, Any?>, vararg keys: String): String? {
    for (k in keys) {
        val v = extra[k]?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        return v
    }
    return null
}

fun extraInt(extra: Map<String, Any?>, key: String, default: Int): Int =
    (extra[key] as? Number)?.toInt() ?: extra[key]?.toString()?.toIntOrNull() ?: default

fun extraLong(extra: Map<String, Any?>, key: String, default: Long): Long =
    (extra[key] as? Number)?.toLong() ?: extra[key]?.toString()?.toLongOrNull() ?: default

fun extraDouble(extra: Map<String, Any?>, key: String, default: Double): Double =
    (extra[key] as? Number)?.toDouble() ?: extra[key]?.toString()?.toDoubleOrNull() ?: default

fun extraStringSet(extra: Map<String, Any?>, vararg keys: String): Set<String> {
    for (k in keys) {
        val v = extra[k] ?: continue
        val s = csvToSet(v)
        if (s.isNotEmpty()) return s
    }
    return emptySet()
}
