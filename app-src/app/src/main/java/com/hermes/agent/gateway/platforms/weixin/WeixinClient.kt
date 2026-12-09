package com.hermes.agent.gateway.platforms.weixin

import com.hermes.agent.plugins.platforms.PlatformJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

// iLink HTTP client — asal `weixin.py` ke `_headers`, `_api_request`,
// `_api_post`, `_api_get`, `_get_updates`, `_send_items`,
// `_send_message`, `_get_config`, `_get_upload_url`,
// `_upload_ciphertext`, `_download_bytes`, `_fetch_qr` ka OkHttp roop.
//
// Header ka khaas hissa: `X-WECHAT-UIN` har request par naya random
// hota hai — 4 random bytes big-endian uint → decimal string → base64
// (asal `_headers`). `AuthorizationType: ilink_bot_token` hamesha;
// `Authorization: Bearer <token>` sirf token ho toh.
//
// Timeout asal jaisi hai: aiohttp `ClientTimeout` ki jagah OkHttp
// per-call timeout (`newBuilder().readTimeout(...)`) — asal ne bhi
// `asyncio.wait_for` se enforce kiya tha, ClientTimeout se nahi.

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()

/** Asal `_headers(token, body)` — har call par naya random UIN. */
fun weixinIlinkHeaders(token: String?, body: String): Map<String, String> {
    val random = ByteArray(4).also { SecureRandom().nextBytes(it) }
    val uint = ((random[0].toLong() and 0xFF) shl 24) or
        ((random[1].toLong() and 0xFF) shl 16) or
        ((random[2].toLong() and 0xFF) shl 8) or
        (random[3].toLong() and 0xFF)
    val uin = Base64.getEncoder().encodeToString(uint.toString().toByteArray(Charsets.UTF_8))
    val headers = mutableMapOf(
        "Content-Type" to "application/json",
        "AuthorizationType" to "ilink_bot_token",
        "Content-Length" to body.toByteArray(Charsets.UTF_8).size.toString(),
        "X-WECHAT-UIN" to uin,
        "iLink-App-Id" to WEIXIN_ILINK_APP_ID,
        "iLink-App-ClientVersion" to WEIXIN_ILINK_APP_CLIENT_VERSION.toString()
    )
    if (!token.isNullOrEmpty()) headers["Authorization"] = "Bearer $token"
    return headers
}

/** iLink POST body — asal `_api_post`: payload + `base_info.channel_version`. */
fun weixinIlinkBody(payload: JsonObject): String {
    val merged = buildJsonObject {
        for ((key, value) in payload) put(key, value)
        put("base_info", buildJsonObject { put("channel_version", WEIXIN_CHANNEL_VERSION) })
    }
    return PlatformJson.encodeToString(JsonObject.serializer(), merged)
}

/** iLink `ret` / `errcode` — asal poll/send checks. */
fun weixinRetOf(resp: JsonObject): Int? = resp["ret"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
fun weixinErrcodeOf(resp: JsonObject): Int? = resp["errcode"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
fun weixinErrmsgOf(resp: JsonObject): String =
    resp["errmsg"]?.jsonPrimitive?.contentOrNull
        ?: resp["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()

/** `ret`/`errcode` dono 0 ya missing ho toh kamyab (asal checks). */
fun weixinIsOk(resp: JsonObject): Boolean {
    val ret = weixinRetOf(resp)
    val errcode = weixinErrcodeOf(resp)
    return (ret == null || ret == 0) && (errcode == null || errcode == 0)
}

/** QR status — asal `qr_login` poll loop ke status strings. */
enum class WeixinQrStatus { WAIT, SCANNED, SCANNED_BUT_REDIRECT, EXPIRED, CONFIRMED, UNKNOWN }

fun weixinQrStatusOf(value: String?): WeixinQrStatus = when (value?.trim()) {
    "wait" -> WeixinQrStatus.WAIT
    "scaned" -> WeixinQrStatus.SCANNED
    "scaned_but_redirect" -> WeixinQrStatus.SCANNED_BUT_REDIRECT
    "expired" -> WeixinQrStatus.EXPIRED
    "confirmed" -> WeixinQrStatus.CONFIRMED
    else -> WeixinQrStatus.UNKNOWN
}

/**
 * iLink client — ek adapter ke do session hote hain asal me (poll +
 * send); yaha ek client dono kaam karta hai, timeout per-call badalta
 * hai. OkHttpClient thread-safe hai, dobara banana zaroori nahi.
 */
class WeixinIlinkClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    private fun clientWithTimeout(timeoutMs: Int): OkHttpClient =
        http.newBuilder().readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS).build()

    /** Asal `_api_post` — JSON POST, galti par `RuntimeException` (asal `RuntimeError`). */
    fun apiPost(baseUrl: String, endpoint: String, payload: JsonObject, token: String?, timeoutMs: Int): JsonObject {
        val body = weixinIlinkBody(payload)
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/$endpoint")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .apply { weixinIlinkHeaders(token, body).forEach { (k, v) -> header(k, v) } }
            .build()
        clientWithTimeout(timeoutMs).newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw RuntimeException("iLink POST $endpoint HTTP ${resp.code}: ${raw.take(200)}")
            }
            return PlatformJson.parseToJsonElement(raw).jsonObject
        }
    }

    /** Asal `_api_get` — sirf App-Id headers, koi token nahi. */
    fun apiGet(baseUrl: String, endpoint: String, timeoutMs: Int): JsonObject {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/$endpoint")
            .get()
            .header("iLink-App-Id", WEIXIN_ILINK_APP_ID)
            .header("iLink-App-ClientVersion", WEIXIN_ILINK_APP_CLIENT_VERSION.toString())
            .build()
        clientWithTimeout(timeoutMs).newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw RuntimeException("iLink GET $endpoint HTTP ${resp.code}: ${raw.take(200)}")
            }
            return PlatformJson.parseToJsonElement(raw).jsonObject
        }
    }

    /**
     * Asal `_get_updates` — timeout ho toh khaali result (asal
     * `TimeoutError` → `{"ret": 0, "msgs": [], ...}`), taaki long-poll
     * ka khaali cycle fail na mane.
     */
    fun getUpdates(baseUrl: String, token: String, syncBuf: String, timeoutMs: Int): JsonObject {
        return try {
            apiPost(
                baseUrl, WEIXIN_EP_GET_UPDATES,
                buildJsonObject { put("get_updates_buf", syncBuf) },
                token, timeoutMs
            )
        } catch (e: java.net.SocketTimeoutException) {
            buildJsonObject {
                put("ret", 0)
                put("get_updates_buf", syncBuf)
            }
        } catch (e: java.io.InterruptedIOException) {
            buildJsonObject {
                put("ret", 0)
                put("get_updates_buf", syncBuf)
            }
        }
    }

    /** Asal `_send_items` — ek `sendmessage` call, `item_list` samet. */
    fun sendItems(
        baseUrl: String, token: String, to: String, itemList: List<JsonObject>,
        contextToken: String?, clientId: String, timeoutMs: Int = WEIXIN_API_TIMEOUT_MS
    ): JsonObject {
        val message = buildJsonObject {
            put("from_user_id", "")
            put("to_user_id", to)
            put("client_id", clientId)
            put("message_type", WEIXIN_MSG_TYPE_BOT)
            put("message_state", WEIXIN_MSG_STATE_FINISH)
            put("item_list", buildJsonArray { for (item in itemList) add(item) })
            if (!contextToken.isNullOrEmpty()) put("context_token", contextToken)
        }
        return apiPost(baseUrl, WEIXIN_EP_SEND_MESSAGE, buildJsonObject { put("msg", message) }, token, timeoutMs)
    }

    /** Asal `_send_message` — ek text item. */
    fun sendMessageText(
        baseUrl: String, token: String, to: String, text: String,
        contextToken: String?, clientId: String
    ): JsonObject {
        require(text.isNotBlank()) { "_send_message: text must not be empty" }
        val item = buildJsonObject {
            put("type", WEIXIN_ITEM_TEXT)
            put("text_item", buildJsonObject { put("text", text) })
        }
        return sendItems(baseUrl, token, to, listOf(item), contextToken, clientId)
    }

    /** Asal `_get_config` — typing ticket ke liye. */
    fun getConfig(baseUrl: String, token: String, userId: String, contextToken: String?): JsonObject {
        val payload = buildJsonObject {
            put("ilink_user_id", userId)
            if (!contextToken.isNullOrEmpty()) put("context_token", contextToken)
        }
        return apiPost(baseUrl, WEIXIN_EP_GET_CONFIG, payload, token, WEIXIN_CONFIG_TIMEOUT_MS)
    }

    /** Asal `_get_upload_url` — media upload ke liye. */
    fun getUploadUrl(
        baseUrl: String, token: String, toUserId: String, mediaType: Int, filekey: String,
        rawsize: Int, rawfilemd5: String, filesize: Int, aeskeyHex: String
    ): JsonObject {
        val payload = buildJsonObject {
            put("filekey", filekey)
            put("media_type", mediaType)
            put("to_user_id", toUserId)
            put("rawsize", rawsize)
            put("rawfilemd5", rawfilemd5)
            put("filesize", filesize)
            put("no_need_thumb", true)
            put("aeskey", aeskeyHex)
        }
        return apiPost(baseUrl, WEIXIN_EP_GET_UPLOAD_URL, payload, token, WEIXIN_API_TIMEOUT_MS)
    }

    /**
     * Asal `_upload_ciphertext` — ciphertext POST (PUT 404 deta hai,
     * isliye POST). Kamyabi par `x-encrypted-param` header wapas;
     * na mile toh galti.
     */
    fun uploadCiphertext(ciphertext: ByteArray, uploadUrl: String): String {
        val req = Request.Builder()
            .url(uploadUrl)
            .post(ciphertext.toRequestBody(OCTET_MEDIA_TYPE))
            .header("Content-Type", "application/octet-stream")
            .build()
        clientWithTimeout((WEIXIN_CDN_UPLOAD_TIMEOUT_SECONDS * 1000).toInt()).newCall(req).execute().use { resp ->
            val param = if (resp.isSuccessful) resp.header("x-encrypted-param") else null
            if (param != null) {
                resp.body?.close()
                return param
            }
            val raw = resp.body?.string().orEmpty().take(200)
            if (resp.isSuccessful) throw RuntimeException("CDN upload missing x-encrypted-param header: $raw")
            throw RuntimeException("CDN upload HTTP ${resp.code}: $raw")
        }
    }

    /** Asal `_download_bytes` — poora body bytes me. */
    fun downloadBytes(url: String, timeoutSeconds: Double = WEIXIN_DOWNLOAD_TIMEOUT_SECONDS): ByteArray {
        val req = Request.Builder().url(url).get().build()
        clientWithTimeout((timeoutSeconds * 1000).toInt()).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("Download HTTP ${resp.code}: $url")
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    /** Asal `_fetch_qr` — `(qrcode, qrcode_img_content)`. */
    fun fetchQr(botType: String = WEIXIN_QR_DEFAULT_BOT_TYPE): Pair<String, String> {
        val resp = apiGet(
            WEIXIN_ILINK_BASE_URL, "$WEIXIN_EP_GET_BOT_QR?bot_type=$botType", WEIXIN_QR_TIMEOUT_MS
        )
        val value = resp["qrcode"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val url = resp["qrcode_img_content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return value to url
    }

    /** Asal QR poll — `get_qrcode_status?qrcode=...` (base URL redirect ho sakta hai). */
    fun qrStatus(baseUrl: String, qrcodeValue: String): JsonObject =
        apiGet(baseUrl, "$WEIXIN_EP_GET_QR_STATUS?qrcode=${urlEncode(qrcodeValue)}", WEIXIN_QR_TIMEOUT_MS)

    /** Asal `_send_typing` — `sendtyping` call. */
    fun sendTyping(baseUrl: String, token: String, chatId: String, typingTicket: String, status: Int): JsonObject {
        val payload = buildJsonObject {
            put("ilink_user_id", chatId)
            put("typing_ticket", typingTicket)
            put("status", status)
        }
        return apiPost(baseUrl, WEIXIN_EP_SEND_TYPING, payload, token, WEIXIN_CONFIG_TIMEOUT_MS)
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
}
