package com.hermes.agent.gateway.platforms.weixin

import com.hermes.agent.plugins.platforms.PlatformJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Weixin disk stores — asal `weixin.py` ke `_account_dir`,
// `save_weixin_account` / `load_weixin_account`,
// `ContextTokenStore`, `_load_sync_buf` / `_save_sync_buf` ka roop.
//
// Layout asal jaisa hi hai, Hermes home ke andar:
//   `<home>/weixin/accounts/<account_id>.json` — token/base_url/user_id
//   `<home>/weixin/accounts/<account_id>.context-tokens.json` — peer → context_token
//   `<home>/weixin/accounts/<account_id>.sync.json` — get_updates_buf
//
// Android par `hermesHomeDir` HermesApp deta hai; null ho toh sab
// kuch sirf memory me rehta hai (restart par context token / sync
// cursor kho jata hai — dobara poll karne par dedup fir bhi kaam
// karta hai, bas kuch message dobara aa sakta hai).

/** Asal `_account_dir` — `<home>/weixin/accounts` (bana kar). */
fun weixinAccountDir(hermesHomeDir: File?): File? {
    if (hermesHomeDir == null) return null
    return File(hermesHomeDir, "weixin/accounts").apply { mkdirs() }
}

private fun readJsonFile(file: File): JsonObject? {
    if (!file.exists()) return null
    return try {
        val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        PlatformJson.parseToJsonElement(text) as? JsonObject
    } catch (e: Exception) {
        null
    }
}

private fun writeJsonFile(file: File, obj: JsonObject) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeText(PlatformJson.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8)
    if (!tmp.renameTo(file)) {
        file.writeText(PlatformJson.encodeToString(JsonObject.serializer(), obj), Charsets.UTF_8)
    }
}

/** Asal `save_weixin_account` — account JSON likho (0600 jaisi private file). */
fun weixinSaveAccount(hermesHomeDir: File?, accountId: String, token: String, baseUrl: String, userId: String = "") {
    val dir = weixinAccountDir(hermesHomeDir) ?: return
    val savedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
    val file = File(dir, "$accountId.json")
    writeJsonFile(
        file,
        buildJsonObject {
            put("token", token)
            put("base_url", baseUrl)
            put("user_id", userId)
            put("saved_at", savedAt)
        }
    )
    runCatching { file.setReadable(false, false); file.setReadable(true, true) }
    runCatching { file.setWritable(false, false); file.setWritable(true, true) }
}

/** Asal `load_weixin_account`. */
fun weixinLoadAccount(hermesHomeDir: File?, accountId: String): JsonObject? {
    val dir = weixinAccountDir(hermesHomeDir) ?: return null
    return readJsonFile(File(dir, "$accountId.json"))
}

/** Asal `_load_sync_buf` — `get_updates_buf` cursor. */
fun weixinLoadSyncBuf(hermesHomeDir: File?, accountId: String): String {
    val dir = weixinAccountDir(hermesHomeDir) ?: return ""
    val data = readJsonFile(File(dir, "$accountId.sync.json")) ?: return ""
    return data["get_updates_buf"]?.jsonPrimitive?.contentOrNull.orEmpty()
}

/** Asal `_save_sync_buf`. */
fun weixinSaveSyncBuf(hermesHomeDir: File?, accountId: String, syncBuf: String) {
    val dir = weixinAccountDir(hermesHomeDir) ?: return
    writeJsonFile(
        File(dir, "$accountId.sync.json"),
        buildJsonObject { put("get_updates_buf", syncBuf) }
    )
}

/**
 * Asal `ContextTokenStore` — account + peer key wala `context_token`
 * cache, disk par persist hota hai. `set` ke baad likhna sync hai
 * (asal me off-loop flush + lock tha; Android par IO dispatcher
 * se bulao).
 */
class WeixinContextTokenStore(private val hermesHomeDir: File?) {
    private val cache = LinkedHashMap<String, String>()
    private val lock = Any()

    private fun key(accountId: String, userId: String): String = "$accountId:$userId"

    /** Asal `restore` — disk se token wapas lao. */
    fun restore(accountId: String): Int {
        val dir = weixinAccountDir(hermesHomeDir) ?: return 0
        val data = readJsonFile(File(dir, "$accountId.context-tokens.json")) ?: return 0
        var count = 0
        synchronized(lock) {
            for ((userId, tokenEl) in data) {
                val token = tokenEl.jsonPrimitive.contentOrNull?.takeIf { it.isNotEmpty() } ?: continue
                cache[key(accountId, userId)] = token
                count++
            }
        }
        return count
    }

    /** Asal `get`. */
    fun get(accountId: String, userId: String): String? = synchronized(lock) {
        cache[key(accountId, userId)]
    }

    /** Asal `set` — memory + disk (ek account ke token ek file me). */
    fun set(accountId: String, userId: String, token: String) {
        val payload: Map<String, String>
        synchronized(lock) {
            cache[key(accountId, userId)] = token
            val prefix = "$accountId:"
            payload = cache.entries
                .filter { it.key.startsWith(prefix) }
                .associate { it.key.removePrefix(prefix) to it.value }
        }
        val dir = weixinAccountDir(hermesHomeDir) ?: return
        runCatching {
            writeJsonFile(
                File(dir, "$accountId.context-tokens.json"),
                buildJsonObject { for ((k, v) in payload) put(k, v) }
            )
        }
    }

    /** Asal stale-session retry me token drop karna. */
    fun drop(accountId: String, userId: String) {
        synchronized(lock) { cache.remove(key(accountId, userId)) }
        val dir = weixinAccountDir(hermesHomeDir) ?: return
        runCatching {
            val prefix = "$accountId:"
            val payload = synchronized(lock) {
                cache.entries.filter { it.key.startsWith(prefix) }
                    .associate { it.key.removePrefix(prefix) to it.value }
            }
            writeJsonFile(
                File(dir, "$accountId.context-tokens.json"),
                buildJsonObject { for ((k, v) in payload) put(k, v) }
            )
        }
    }
}

/** Typing ticket cache — asal `TypingTicketCache` (TTL 600s). */
class WeixinTypingTicketCache(private val ttlSeconds: Double = WEIXIN_TYPING_TICKET_TTL_SECONDS.toDouble()) {
    private val cache = LinkedHashMap<String, Pair<String, Long>>()
    private val lock = Any()

    fun get(userId: String): String? = synchronized(lock) {
        val entry = cache[userId] ?: return null
        if (System.currentTimeMillis() - entry.second < (ttlSeconds * 1000).toLong()) return entry.first
        cache.remove(userId)
        null
    }

    fun set(userId: String, ticket: String) = synchronized(lock) {
        cache[userId] = ticket to System.currentTimeMillis()
    }
}
