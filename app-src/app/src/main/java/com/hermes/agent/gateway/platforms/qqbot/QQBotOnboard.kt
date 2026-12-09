package com.hermes.agent.gateway.platforms.qqbot

import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.net.URLEncoder

// QQBot scan-to-configure (QR onboard) — asal
// `gateway/platforms/qqbot/onboard.py` ka Android roop. Feishu
// pattern jaisa: create task → QR dikhao → poll → decrypt.
//   POST q.qq.com/lite/create_bind_task {key} → data.task_id
//   POST q.qq.com/lite/poll_bind_result {task_id} → data {status,
//     bot_appid, bot_encrypt_secret, user_openid}
// QR code Android par koi qrcode lib nahi banata — `buildConnectUrl`
// URL deta hai, UI use QR me badalta hai (ya browser me kholta hai).
// Secret sirf is phone par decrypt hota hai (AES-256-GCM key jo
// create me bheji gayi thi); key kabhi server ko wapas nahi jati.

/** Bind status — asal `BindStatus` (0 none, 1 pending, 2 completed, 3 expired). */
enum class QQBotBindStatus(val code: Int) {
    NONE(0),
    PENDING(1),
    COMPLETED(2),
    EXPIRED(3);

    companion object {
        fun fromCode(code: Int): QQBotBindStatus =
            entries.firstOrNull { it.code == code } ?: NONE
    }
}

/** QR registration ka natija — asal `qr_register` return dict. */
data class QQBotOnboardResult(
    val appId: String,
    val clientSecret: String,
    val userOpenid: String = ""
)

/** Poll ka natija — asal `_poll_bind_result` tuple. */
data class QQBotBindPoll(
    val status: QQBotBindStatus,
    val appId: String = "",
    val encryptedSecret: String = "",
    val userOpenid: String = ""
)

/** QR-code target URL banao — asal `build_connect_url`. */
fun qqBotBuildConnectUrl(taskId: String, portalHost: String = QQBOT_DEFAULT_PORTAL_HOST): String {
    val encoded = URLEncoder.encode(taskId, "UTF-8")
    return "https://$portalHost/qqbot/openclaw/connect.html?task_id=$encoded&_wv=2&source=hermes"
}

/**
 * Onboarding flow — asal `qr_register`.
 *
 * @param http OkHttp client (HermesApp ka shared client bhi chalega).
 * @param portalHost portal host (default `q.qq.com`; `QQ_PORTAL_HOST` se badlo).
 * @param timeoutSeconds poora flow timeout (asal 600s).
 * @param onQrUrl QR URL milte hi bulaya jata hai — UI yahan QR dikhata hai.
 * @param log logger (default chup).
 * @return `QQBotOnboardResult` ya null (fail / expire / timeout).
 */
class QQBotOnboard(
    private val http: OkHttpClient,
    private val portalHost: String = QQBOT_DEFAULT_PORTAL_HOST,
    private val timeoutSeconds: Int = 600,
    private val onQrUrl: ((url: String) -> Unit)? = null,
    private val log: (String) -> Unit = {}
) {
    /** Max QR refresh — asal `_MAX_REFRESHES` (3). */
    private val maxRefreshes = 3

    private suspend fun portalPost(path: String, payloadJson: String): JsonObject {
        val result = platformPostJson(
            http,
            "https://$portalHost$path",
            payloadJson,
            mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "User-Agent" to qqBotBuildUserAgent()
            )
        )
        val text = when (result) {
            is PlatformHttpResult.Ok -> result.body
            is PlatformHttpResult.Error -> throw RuntimeException(
                "QQBot onboard POST $path failed [${result.status}]: ${result.message}"
            )
        }
        val obj = runCatching { PlatformJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw RuntimeException("QQBot onboard bad JSON from $path")
        val retcode = obj["retcode"]?.jsonPrimitive?.intOrNull
        if (retcode != null && retcode != 0) {
            throw RuntimeException(obj["msg"]?.jsonPrimitive?.contentOrNull ?: "portal POST $path failed")
        }
        return obj
    }

    /** Bind task banao — asal `_create_bind_task` (task_id, aes_key_base64). */
    suspend fun createBindTask(): Pair<String, String> {
        val key = qqBotGenerateBindKey()
        val data = portalPost(
            QQBOT_ONBOARD_CREATE_PATH,
            qqBotMapToJsonString(mapOf("key" to key))
        )
        val taskId = data["data"]?.jsonObject?.get("task_id")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (taskId.isEmpty()) throw RuntimeException("create_bind_task: missing task_id in response")
        log("create_bind_task ok: task_id=$taskId")
        return taskId to key
    }

    /** Bind result poll karo — asal `_poll_bind_result`. */
    suspend fun pollBindResult(taskId: String): QQBotBindPoll {
        val data = portalPost(
            QQBOT_ONBOARD_POLL_PATH,
            qqBotMapToJsonString(mapOf("task_id" to taskId))
        )
        val d = data["data"]?.jsonObject ?: JsonObject(emptyMap())
        return QQBotBindPoll(
            status = QQBotBindStatus.fromCode(d["status"]?.jsonPrimitive?.intOrNull ?: 0),
            appId = d["bot_appid"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            encryptedSecret = d["bot_encrypt_secret"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            userOpenid = d["user_openid"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
    }

    /**
     * Poora QR registration flow — asal `qr_register`: task banao,
     * QR URL do, poll karo; expire ho toh 3 baar tak refresh, 600s
     * timeout. Complete par secret decrypt karke result do.
     */
    suspend fun qrRegister(): QQBotOnboardResult? {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        for (refreshCount in 0..maxRefreshes) {
            val (taskId, aesKey) = try {
                createBindTask()
            } catch (e: Exception) {
                log("[QQBot onboard] Failed to create bind task: $e")
                return null
            }
            val url = qqBotBuildConnectUrl(taskId, portalHost)
            onQrUrl?.invoke(url)
            log("[QQBot onboard] Scan QR / open URL: $url")
            while (System.currentTimeMillis() < deadline) {
                val poll = try {
                    pollBindResult(taskId)
                } catch (e: Exception) {
                    delay(QQBOT_ONBOARD_POLL_INTERVAL_MILLIS)
                    continue
                }
                if (poll.status == QQBotBindStatus.COMPLETED) {
                    val clientSecret = qqBotDecryptSecret(poll.encryptedSecret, aesKey)
                    log("[QQBot onboard] QR scan complete! (App ID: ${poll.appId})")
                    return QQBotOnboardResult(
                        appId = poll.appId,
                        clientSecret = clientSecret,
                        userOpenid = poll.userOpenid
                    )
                }
                if (poll.status == QQBotBindStatus.EXPIRED) {
                    if (refreshCount >= maxRefreshes) {
                        log("[QQBot onboard] QR code expired $maxRefreshes times — giving up")
                        return null
                    }
                    log("[QQBot onboard] QR code expired, refreshing... (${refreshCount + 1}/$maxRefreshes)")
                    break
                }
                delay(QQBOT_ONBOARD_POLL_INTERVAL_MILLIS)
            }
            if (System.currentTimeMillis() >= deadline) {
                log("[QQBot onboard] Poll timed out after ${timeoutSeconds}s")
                return null
            }
        }
        return null
    }
}
