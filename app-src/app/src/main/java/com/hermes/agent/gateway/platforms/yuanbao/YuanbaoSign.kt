package com.hermes.agent.gateway.platforms.yuanbao

import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.hmacSha256Hex
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

// Sign-token — asal `gateway/platforms/yuanbao.py` ka `SignManager`.
//
// Flow: POST `{api_domain}/api/v5/robotLogic/sign-token` — body me
// app_key + nonce + timestamp (Beijing, +08:00) + HMAC-SHA256 signature
// (key=app_secret, msg=nonce+timestamp+app_key+app_secret). Kamyabi par
// `data` me token + bot_id + duration (seconds) milta hai. Token cache
// me rehta hai, expiry se 60s pehle refresh hota hai. Retryable code
// 10099 par 3 baar retry (1s gap). Koi secret code me nahi — app_key /
// app_secret sirf user-saved config se aate hain.

/** Sign-token path — asal `SignManager.TOKEN_PATH`. */
const val YUANBAO_SIGN_TOKEN_PATH = "/api/v5/robotLogic/sign-token"

/** Retryable sign-token code — asal `SignManager.RETRYABLE_CODE`. */
const val YUANBAO_SIGN_RETRYABLE_CODE = 10099

/** Max retries — asal `SignManager.MAX_RETRIES`. */
const val YUANBAO_SIGN_MAX_RETRIES = 3

/** Retry gap — asal `SignManager.RETRY_DELAY_S`. */
const val YUANBAO_SIGN_RETRY_DELAY_MS = 1000L

/** Cache expiry margin — asal `SignManager.CACHE_REFRESH_MARGIN_S`. */
const val YUANBAO_SIGN_CACHE_REFRESH_MARGIN_SECONDS = 60L

/** Sign-token HTTP timeout — asal `SignManager.HTTP_TIMEOUT_S`. */
const val YUANBAO_SIGN_HTTP_TIMEOUT_SECONDS = 10L

/** App version header — asal `_APP_VERSION` / `_BOT_VERSION` (Hermes version). */
const val YUANBAO_APP_VERSION = "1.0.0"

/** Sign-token ka natija — asal `fetch()` ka `data` dict. */
data class YuanbaoSignToken(
    val token: String,
    val botId: String,
    val durationSeconds: Long,
    val product: String = "",
    val source: String = "",
    /** Epoch millis — is waqt ke baad token expire mana jata hai. */
    val expireAtMillis: Long = 0L
) {
    fun isValid(nowMillis: Long = System.currentTimeMillis()): Boolean =
        token.isNotEmpty() && expireAtMillis - nowMillis > YUANBAO_SIGN_CACHE_REFRESH_MARGIN_SECONDS * 1000
}

/**
 * HMAC-SHA256 signature — asal `SignManager.compute_signature`:
 * `HMAC-SHA256(key=app_secret, msg=nonce+timestamp+app_key+app_secret)`.
 */
fun yuanbaoComputeSignature(nonce: String, timestamp: String, appKey: String, appSecret: String): String =
    hmacSha256Hex(
        appSecret.toByteArray(Charsets.UTF_8),
        (nonce + timestamp + appKey + appSecret).toByteArray(Charsets.UTF_8)
    )

/**
 * Beijing-time ISO-8601 timestamp, milliseconds ke bina —
 * asal `SignManager.build_timestamp` (`2006-01-02T15:04:05+08:00`).
 */
fun yuanbaoBuildTimestamp(now: ZonedDateTime = ZonedDateTime.now(ZoneOffset.ofHours(8))): String =
    now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx"))

/** Sign-token manager — asal `SignManager` (class-level cache + per-app_key lock). */
class YuanbaoSignManager(
    private val http: okhttp3.OkHttpClient = defaultPlatformHttpClient(
        connectSeconds = YUANBAO_SIGN_HTTP_TIMEOUT_SECONDS,
        readSeconds = YUANBAO_SIGN_HTTP_TIMEOUT_SECONDS
    ),
    private val appVersion: String = YUANBAO_APP_VERSION,
    private val operationSystem: String = "android",
    private val botVersion: String = YUANBAO_APP_VERSION
) {
    private data class CacheEntry(val token: YuanbaoSignToken)

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(appKey: String): Mutex = locks.getOrPut(appKey) { Mutex() }

    /** Expired entries hatao — asal `SignManager.purge_expired`; ginati deta hai. */
    fun purgeExpired(nowMillis: Long = System.currentTimeMillis()): Int {
        var purged = 0
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.token.expireAtMillis <= nowMillis) {
                it.remove()
                purged++
            }
        }
        return purged
    }

    /** Cache saaf karo (disconnect par) — asal `SignManager.clear_locks` ka hissa. */
    fun clear() {
        cache.clear()
        locks.clear()
    }

    /**
     * Sign-token lao — asal `SignManager.fetch`: POST sign-token, retryable
     * code 10099 par `MAX_RETRIES` baar retry. Galti par exception.
     */
    suspend fun fetch(appKey: String, appSecret: String, apiDomain: String, routeEnv: String = ""): YuanbaoSignToken {
        val url = apiDomain.trimEnd('/') + YUANBAO_SIGN_TOKEN_PATH
        var lastError: Exception? = null
        for (attempt in 0..YUANBAO_SIGN_MAX_RETRIES) {
            val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
                .joinToString("") { b -> "%02x".format(b) }
            val timestamp = yuanbaoBuildTimestamp()
            val body = buildString {
                append("{\"app_key\":")
                append(jsonString(appKey))
                append(",\"nonce\":")
                append(jsonString(nonce))
                append(",\"signature\":")
                append(jsonString(yuanbaoComputeSignature(nonce, timestamp, appKey, appSecret)))
                append(",\"timestamp\":")
                append(jsonString(timestamp))
                append("}")
            }
            val headers = buildMap<String, String> {
                put("Content-Type", "application/json")
                put("X-AppVersion", appVersion)
                put("X-OperationSystem", operationSystem)
                put("X-Instance-Id", YUANBAO_HERMES_INSTANCE_ID.toString())
                put("X-Bot-Version", botVersion)
                if (routeEnv.isNotEmpty()) put("X-Route-Env", routeEnv)
            }
            val result = platformPostJson(http, url, body, headers)
            val ok = (result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Ok)
                ?: throw RuntimeException("Sign token API returned ${(result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Error)?.status ?: 0}: ${(result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Error)?.message?.take(200) ?: ""}")
            val root = try {
                PlatformJson.parseToJsonElement(ok.body) as? JsonObject
            } catch (e: Exception) {
                throw IllegalArgumentException("Sign token response parse error: ${e.message}")
            } ?: throw IllegalArgumentException("Sign token response parse error: not an object")
            val code = root["code"]?.jsonPrimitive?.longOrNull ?: -1L
            if (code == 0L) {
                val data = root["data"] as? JsonObject
                    ?: throw IllegalArgumentException("Sign token response missing 'data' field")
                val duration = data["duration"]?.jsonPrimitive?.longOrNull ?: 0L
                val ttl = if (duration > 0) duration else 3600L
                return YuanbaoSignToken(
                    token = data["token"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    botId = data["bot_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    durationSeconds = duration,
                    product = data["product"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    source = data["source"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    expireAtMillis = System.currentTimeMillis() + ttl * 1000
                )
            }
            if (code != YUANBAO_SIGN_RETRYABLE_CODE.toLong() || attempt >= YUANBAO_SIGN_MAX_RETRIES) {
                throw RuntimeException("Sign token error: code=$code, msg=${root["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()}")
            }
            lastError = RuntimeException("Sign token retryable: code=$code")
            kotlinx.coroutines.delay(YUANBAO_SIGN_RETRY_DELAY_MS)
        }
        throw RuntimeException("Sign token failed: max retries exceeded").also {
            lastError?.let { e -> it.addSuppressed(e) }
        }
    }

    /**
     * Valid cached token lo, warna fetch karo — asal `SignManager.get_token`.
     * Double-checked locking: pehle cache, phir lock ke andar dobara.
     */
    suspend fun getToken(appKey: String, appSecret: String, apiDomain: String, routeEnv: String = ""): YuanbaoSignToken {
        purgeExpired()
        cache[appKey]?.token?.let { if (it.isValid()) return it }
        return lockFor(appKey).withLock {
            cache[appKey]?.token?.let { if (it.isValid()) return@withLock it }
            val fresh = fetch(appKey, appSecret, apiDomain, routeEnv)
            cache[appKey] = CacheEntry(fresh)
            fresh
        }
    }

    /** Cache saaf karke dobara sign karo — asal `SignManager.force_refresh`. */
    suspend fun forceRefresh(appKey: String, appSecret: String, apiDomain: String, routeEnv: String = ""): YuanbaoSignToken =
        lockFor(appKey).withLock {
            cache.remove(appKey)
            val fresh = fetch(appKey, appSecret, apiDomain, routeEnv)
            cache[appKey] = CacheEntry(fresh)
            fresh
        }

    private fun jsonString(raw: String): String {
        val sb = StringBuilder("\"")
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append("\"")
        return sb.toString()
    }
}
