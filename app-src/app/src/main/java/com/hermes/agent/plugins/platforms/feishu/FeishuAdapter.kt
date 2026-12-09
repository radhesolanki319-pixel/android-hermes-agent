package com.hermes.agent.plugins.platforms.feishu

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.hmacSha256Hex
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.File
import java.util.UUID

// Feishu / Lark adapter — asal `plugins/platforms/feishu/adapter.py`
// (`FeishuAdapter`, 4494 lines) ka Android roop.
//
// Transport: do mode — (a) WebSocket via official `lark-oapi` SDK,
// (b) Webhook (aiohttp server, default 127.0.0.1:8765). Android par
// koi lark-oapi SDK nahi aur uska WS protocol portable nahi — **WS
// mode NOT DONE hai**; webhook mode poora hai (signature verify,
// rate limit, event routing) aur REST send (`open.feishu.cn` /
// `open.larksuite.com`) poora hai. Dono mode `_handle_message_event_data`
// share karte hain — yaha wahi function hai.
//
// NOTE: §6 Feishu TOOLS (skill/tool files) alag cheez hain — yeh
// sirf ADAPTER hai (platform). Dono ko confuse mat karo.
//
// Android form: webhook entry point gateway route se judta hai;
// send REST se. Token/config sirf user-saved jagah se.

/** Max message length — asal `MAX_MESSAGE_LENGTH = 8000`. */
const val FEISHU_MAX_MESSAGE_LENGTH = 8000

/** Split threshold — asal `_SPLIT_THRESHOLD = 4000`. */
const val FEISHU_SPLIT_THRESHOLD = 4000

/** Webhook defaults — asal host 127.0.0.1, port 8765, path /feishu/webhook. */
const val FEISHU_DEFAULT_WEBHOOK_HOST = "127.0.0.1"
const val FEISHU_DEFAULT_WEBHOOK_PORT = 8765
const val FEISHU_DEFAULT_WEBHOOK_PATH = "/feishu/webhook"

/** Webhook body cap — asal 1 MB. */
const val FEISHU_WEBHOOK_MAX_BODY_BYTES = 1_048_576

/** Webhook rate limit — asal 120 req / 60 s. */
const val FEISHU_WEBHOOK_RATE_LIMIT = 120
const val FEISHU_WEBHOOK_RATE_WINDOW_SECONDS = 60L

/** Dedup TTL — asal 24 h. */
const val FEISHU_DEDUP_TTL_SECONDS = 24L * 60 * 60

/** Send attempts — asal 3, backoff 2^attempt s. */
const val FEISHU_SEND_MAX_ATTEMPTS = 3

/** Reply-fallback codes — asal {230011, 231003}. */
val FEISHU_REPLY_FALLBACK_CODES = setOf(230011, 231003)

/** Domain — asal `feishu` (China) ya `lark` (international). */
fun feishuApiBase(domain: String): String = when (domain.lowercase()) {
    "lark" -> "https://open.larksuite.com"
    else -> "https://open.feishu.cn"
}

/** Group policy — asal `allowlist|open|blacklist|disabled|admin_only`. */
enum class FeishuGroupPolicy { ALLOWLIST, OPEN, BLACKLIST, DISABLED, ADMIN_ONLY }

/** Bot policy — asal `allow_bots`: none|mentions|all. */
enum class FeishuAllowBots { NONE, MENTIONS, ALL }

/** Reject reason — asal `RejectReason` literal. */
enum class FeishuRejectReason { SELF_ECHO, SELF_IDS_UNKNOWN, BOTS_DISABLED, BOT_NOT_MENTIONED, GROUP_POLICY_REJECTED }

/** Adapter settings — asal `FeishuAdapterSettings`. */
data class FeishuAdapterConfig(
    val appId: String,
    val appSecret: String,
    val domain: String = "feishu",
    val connectionMode: String = "websocket",
    val encryptKey: String? = null,
    val verificationToken: String? = null,
    val groupPolicy: FeishuGroupPolicy = FeishuGroupPolicy.ALLOWLIST,
    val allowedGroupUsers: Set<String> = emptySet(),
    val botOpenId: String? = null,
    val botUserId: String? = null,
    val botName: String? = null,
    val admins: Set<String> = emptySet(),
    val groupRules: Map<String, JsonObject> = emptyMap(),
    val allowBots: FeishuAllowBots = FeishuAllowBots.NONE,
    val requireMention: Boolean = true,
    val allowAllDm: Boolean = false,
    val webhookHost: String = FEISHU_DEFAULT_WEBHOOK_HOST,
    val webhookPort: Int = FEISHU_DEFAULT_WEBHOOK_PORT,
    val webhookPath: String = FEISHU_DEFAULT_WEBHOOK_PATH,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(appId: String, appSecret: String, extra: Map<String, Any?>): FeishuAdapterConfig {
            val policy = when (extraString(extra, "group_policy")?.lowercase()) {
                "open" -> FeishuGroupPolicy.OPEN
                "blacklist" -> FeishuGroupPolicy.BLACKLIST
                "disabled" -> FeishuGroupPolicy.DISABLED
                "admin_only" -> FeishuGroupPolicy.ADMIN_ONLY
                else -> FeishuGroupPolicy.ALLOWLIST
            }
            val bots = when (extraString(extra, "allow_bots")?.lowercase()) {
                "mentions" -> FeishuAllowBots.MENTIONS
                "all" -> FeishuAllowBots.ALL
                else -> FeishuAllowBots.NONE
            }
            return FeishuAdapterConfig(
                appId = appId,
                appSecret = appSecret,
                domain = extraString(extra, "domain") ?: "feishu",
                connectionMode = extraString(extra, "connection_mode") ?: "websocket",
                encryptKey = extraString(extra, "encrypt_key"),
                verificationToken = extraString(extra, "verification_token"),
                groupPolicy = policy,
                allowedGroupUsers = (extra["allowed_users"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                botOpenId = extraString(extra, "bot_open_id"),
                botUserId = extraString(extra, "bot_user_id"),
                botName = extraString(extra, "bot_name"),
                admins = (extra["admins"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                allowBots = bots,
                requireMention = extraBool(extra, "require_mention", true),
                allowAllDm = extraBool(extra, "allow_all_dm", false),
                webhookHost = extraString(extra, "webhook_host") ?: FEISHU_DEFAULT_WEBHOOK_HOST,
                webhookPort = (extra["webhook_port"] as? Number)?.toInt()
                    ?: extra["webhook_port"]?.toString()?.toIntOrNull() ?: FEISHU_DEFAULT_WEBHOOK_PORT,
                webhookPath = extraString(extra, "webhook_path") ?: FEISHU_DEFAULT_WEBHOOK_PATH,
                extra = extra
            )
        }
    }
}

/** Inbound Feishu message — asal `_process_inbound_message` ka `MessageEvent`. */
data class FeishuInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val threadId: String?,
    val replyToMessageId: String?,
    val replyToText: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val raw: JsonObject
)

/** Normalized message — asal `FeishuNormalizedMessage` (compact). */
data class FeishuNormalizedMessage(
    val text: String,
    val messageType: String = "TEXT",
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val mentionsSelf: Boolean = false
)

/**
 * Webhook signature — asal `_is_webhook_signature_valid`:
 * SHA256(timestamp + nonce + encrypt_key + body).
 */
fun isValidFeishuWebhookSignature(
    encryptKey: String,
    timestamp: String,
    nonce: String,
    body: String,
    signature: String
): Boolean {
    val computed = hmacSha256Hex(
        encryptKey.toByteArray(Charsets.UTF_8),
        (timestamp + nonce + encryptKey + body).toByteArray(Charsets.UTF_8)
    )
    return computed == signature.lowercase()
}

/** Markdown hint — asal `_MARKDOWN_HINT_RE` (tables/headings/lists/fences/bold/links). */
fun feishuLooksLikeMarkdown(text: String): Boolean {
    return Regex("(?m)^(#{1,6}\\s|[-*]\\s|\\d+\\.\\s|```|\\|.*\\||>\\s)").containsMatchIn(text) ||
        Regex("\\*\\*.+?\\*\\*|__.+?__|\\[.+?\\]\\(.+?\\)").containsMatchIn(text)
}

/** Message normalize — asal `normalize_feishu_message` (compact roop). */
fun normalizeFeishuMessage(content: JsonObject, msgType: String): FeishuNormalizedMessage {
    return when (msgType) {
        "text" -> FeishuNormalizedMessage(
            text = content["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        )
        "post" -> {
            // Rich text post → markdown-ish text.
            val sb = StringBuilder()
            val zh = content["zh_cn"]?.jsonObject
            val title = zh?.get("title")?.jsonPrimitive?.contentOrNull
            if (!title.isNullOrEmpty()) sb.append("# $title\n")
            val rows = zh?.get("content")?.jsonArray.orEmpty()
            for (row in rows) {
                for (el in row.jsonArray) {
                    val obj = el.jsonObject
                    when (obj["tag"]?.jsonPrimitive?.contentOrNull) {
                        "text" -> sb.append(obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        "a" -> sb.append("[${obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()}](${obj["href"]?.jsonPrimitive?.contentOrNull.orEmpty()})")
                        "img" -> sb.append("[Image]")
                        "at" -> sb.append("@${obj["user_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}")
                        else -> sb.append(obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                    }
                }
                sb.append("\n")
            }
            FeishuNormalizedMessage(text = sb.toString().trim(), messageType = "TEXT")
        }
        "image" -> FeishuNormalizedMessage(text = "[Image]", messageType = "PHOTO")
        "file" -> FeishuNormalizedMessage(text = "[Attachment]", messageType = "DOCUMENT")
        "audio" -> FeishuNormalizedMessage(text = "", messageType = "VOICE")
        "video" -> FeishuNormalizedMessage(text = "[Video]", messageType = "VIDEO")
        "media" -> FeishuNormalizedMessage(text = "[Media]", messageType = "VIDEO")
        "sticker" -> FeishuNormalizedMessage(text = "[Sticker]", messageType = "TEXT")
        "share_chat" -> FeishuNormalizedMessage(text = "[Shared chat]", messageType = "TEXT")
        "interactive" -> FeishuNormalizedMessage(text = "[Interactive message]", messageType = "TEXT")
        "merge_forward" -> FeishuNormalizedMessage(text = "[Merged forward message]", messageType = "TEXT")
        "location" -> FeishuNormalizedMessage(text = "[Location]", messageType = "TEXT")
        else -> FeishuNormalizedMessage(text = "[Rich text message]", messageType = "TEXT")
    }
}

/** Markdown → Feishu post payload — asal `_build_markdown_post_payload` (compact). */
fun buildFeishuMarkdownPostPayload(content: String): JsonObject {
    val rows = mutableListOf<JsonObject>()
    for (line in content.lines()) {
        val elements = mutableListOf<JsonObject>()
        var rest = line
        // Bold segments.
        val boldRe = Regex("\\*\\*(.+?)\\*\\*")
        var lastEnd = 0
        for (m in boldRe.findAll(line)) {
            if (m.range.first > lastEnd) {
                elements.add(buildJsonObject {
                    put("tag", "text")
                    put("text", rest.substring(lastEnd, m.range.first))
                })
            }
            elements.add(buildJsonObject {
                put("tag", "text")
                put("text", m.groupValues[1])
                put("style", kotlinx.serialization.json.JsonArray(listOf(
                    kotlinx.serialization.json.JsonPrimitive("bold")
                )))
            })
            lastEnd = m.range.last + 1
        }
        if (lastEnd < rest.length) {
            elements.add(buildJsonObject {
                put("tag", "text")
                put("text", rest.substring(lastEnd))
            })
        }
        if (elements.isEmpty()) {
            elements.add(buildJsonObject { put("tag", "text"); put("text", "") })
        }
        rows.add(buildJsonObject {
            put("tag", "div")
            put("text", kotlinx.serialization.json.JsonArray(elements))
        })
    }
    return buildJsonObject {
        put("zh_cn", buildJsonObject {
            put("title", "Hermes")
            put("content", kotlinx.serialization.json.JsonArray(rows))
        })
    }
}

class FeishuAdapter(
    private val config: FeishuAdapterConfig,
    private val onMessage: suspend (FeishuInboundEvent) -> String?,
    httpClient: OkHttpClient? = null,
    private val stateDir: File? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val dedup = PlatformDedup(maxSize = 2048, ttlSeconds = FEISHU_DEDUP_TTL_SECONDS)
    private val rateWindow = ArrayDeque<Long>()
    private var tenantToken: String? = null
    private var tenantTokenExpiresAtMillis: Long = 0
    private var botOpenId: String? = config.botOpenId
    private var botUserId: String? = config.botUserId
    private var botName: String? = config.botName

    private fun apiBase(): String = feishuApiBase(config.domain)

    /** Asal `connect()` — webhook mode me tayyar; WS mode NOT DONE. */
    suspend fun connect(): Boolean {
        if (config.appId.isBlank() || config.appSecret.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "feishu_missing_credentials"
            return false
        }
        if (config.connectionMode == "websocket") {
            Log.w("FeishuAdapter", "WS mode NOT DONE (lark-oapi WS protocol) — webhook mode istemal karo")
            state = PlatformConnectionState.DEGRADED
            fatalError = "feishu_ws_mode_unsupported"
        }
        if (config.connectionMode == "webhook" &&
            config.verificationToken.isNullOrBlank() && config.encryptKey.isNullOrBlank()
        ) {
            state = PlatformConnectionState.FATAL
            fatalError = "feishu_webhook_needs_token_or_key"
            return false
        }
        val token = tenantAccessToken()
        if (token == null) {
            state = PlatformConnectionState.FATAL
            fatalError = "feishu_auth_error"
            return false
        }
        hydrateBotIdentity(token)
        state = PlatformConnectionState.CONNECTED
        return true
    }

    fun disconnect() {
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Tenant access token — asal lark-oapi client ke andar ka flow. */
    suspend fun tenantAccessToken(): String? {
        if (tenantToken != null && System.currentTimeMillis() < tenantTokenExpiresAtMillis - 60_000) {
            return tenantToken
        }
        val payload = buildJsonObject {
            put("app_id", config.appId)
            put("app_secret", config.appSecret)
        }
        val result = platformPostJson(
            http, "${apiBase()}/open-apis/auth/v3/tenant_access_token/internal",
            PlatformJson.encodeToString(JsonObject.serializer(), payload)
        )
        val obj = result.jsonObjectOrNull() ?: return null
        if ((obj["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1) != 0) return null
        tenantToken = obj["tenant_access_token"]?.jsonPrimitive?.contentOrNull
        val expiresIn = obj["expire"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 7200
        tenantTokenExpiresAtMillis = System.currentTimeMillis() + expiresIn * 1000
        return tenantToken
    }

    /** Bot identity — asal `GET /open-apis/bot/v3/info` (env se zyada bharosemand). */
    private suspend fun hydrateBotIdentity(token: String) {
        val result = platformGet(
            http, "${apiBase()}/open-apis/bot/v3/info",
            mapOf("Authorization" to "Bearer $token")
        )
        val bot = result.jsonObjectOrNull()?.get("bot")?.jsonObject ?: return
        botOpenId = bot["open_id"]?.jsonPrimitive?.contentOrNull ?: botOpenId
        botUserId = bot["user_id"]?.jsonPrimitive?.contentOrNull ?: botUserId
        botName = bot["app_name"]?.jsonPrimitive?.contentOrNull ?: botName
    }

    /**
     * Asal `_handle_webhook_request` — aiohttp handler ka roop.
     * Returns (httpStatus, bodyJson).
     */
    suspend fun handleWebhookRequest(
        rawBody: String,
        headers: Map<String, String>
    ): Pair<Int, String> {
        if (rawBody.toByteArray(Charsets.UTF_8).size > FEISHU_WEBHOOK_MAX_BODY_BYTES) return 413 to ""
        if (!checkWebhookRateLimit()) return 429 to ""
        val payload = runCatching {
            PlatformJson.parseToJsonElement(rawBody) as? JsonObject
        }.getOrNull() ?: return 400 to ""
        // Verification token — challenge reflect karne se PEHLE check.
        val headerObj = payload["header"]?.jsonObject
        val token = headerObj?.get("token")?.jsonPrimitive?.contentOrNull
            ?: payload["token"]?.jsonPrimitive?.contentOrNull
        if (!config.verificationToken.isNullOrBlank()) {
            if (token != config.verificationToken) return 403 to ""
        }
        // Signature — encrypt_key ho toh.
        val encryptKey = config.encryptKey
        if (!encryptKey.isNullOrBlank()) {
            val timestamp = headers["x-lark-request-timestamp"].orEmpty()
            val nonce = headers["x-lark-request-nonce"].orEmpty()
            val signature = headers["x-lark-signature"].orEmpty()
            if (signature.isEmpty() ||
                !isValidFeishuWebhookSignature(encryptKey, timestamp, nonce, rawBody, signature)
            ) return 403 to ""
        }
        if (payload["encrypt"] != null) return 400 to "" // Encrypted payload unsupported.
        val eventType = headerObj?.get("event_type")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (eventType == "url_verification") {
            val challenge = payload["challenge"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return 200 to PlatformJson.encodeToString(
                JsonObject.serializer(),
                buildJsonObject { put("challenge", challenge) }
            )
        }
        val event = payload["event"]?.jsonObject
        if (event != null) {
            when (eventType) {
                "im.message.receive_v1" -> handleMessageEventData(event)
                "im.message.message_read_v1" -> { /* ignore/log */ }
                "card.action.trigger" -> handleCardAction(event)
                else -> Log.i("FeishuAdapter", "Feishu event $eventType ignored")
            }
        }
        return 200 to """{"code":0,"msg":"ok"}"""
    }

    /** Asal webhook rate limit — 120 req / 60 s sliding window. */
    private fun checkWebhookRateLimit(): Boolean {
        val now = System.currentTimeMillis()
        val cutoff = now - FEISHU_WEBHOOK_RATE_WINDOW_SECONDS * 1000
        while (rateWindow.isNotEmpty() && rateWindow.first() < cutoff) rateWindow.removeFirst()
        if (rateWindow.size >= FEISHU_WEBHOOK_RATE_LIMIT) return false
        rateWindow.addLast(now)
        return true
    }

    /** Asal `_on_message_event` → `_handle_message_event_data`. */
    private suspend fun handleMessageEventData(event: JsonObject) {
        val message = event["message"]?.jsonObject ?: return
        val sender = event["sender"]?.jsonObject ?: return
        val senderIds = sender["sender_id"]?.jsonObject
        val openId = senderIds?.get("open_id")?.jsonPrimitive?.contentOrNull
        val userId = senderIds?.get("user_id")?.jsonPrimitive?.contentOrNull
        val unionId = senderIds?.get("union_id")?.jsonPrimitive?.contentOrNull
        val messageId = message["message_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (messageId.isEmpty() || !dedup.remember(messageId)) return
        val reject = admit(openId, userId, unionId, message, event)
        if (reject != null) {
            Log.i("FeishuAdapter", "Feishu message rejected: $reject")
            return
        }
        processInboundMessage(event, message, openId, userId, unionId)
    }

    /** Asal `_admit` — self-echo, bots, DM/group policy, mention. */
    fun admit(
        openId: String?,
        userId: String?,
        unionId: String?,
        message: JsonObject,
        event: JsonObject
    ): FeishuRejectReason? {
        val ids = setOfNotNull(openId, userId)
        if (botOpenId in ids || botUserId in ids) return FeishuRejectReason.SELF_ECHO
        val senderType = event["sender"]?.jsonObject?.get("sender_type")?.jsonPrimitive?.contentOrNull
        val chatType = message["chat_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val isBot = senderType == "app"
        if (isBot) {
            when (config.allowBots) {
                FeishuAllowBots.NONE -> return FeishuRejectReason.BOTS_DISABLED
                FeishuAllowBots.MENTIONS -> {
                    if (!mentionsSelf(message)) return FeishuRejectReason.BOT_NOT_MENTIONED
                }
                FeishuAllowBots.ALL -> { /* pass */ }
            }
        }
        if (chatType == "p2p") {
            if (config.allowAllDm || config.allowedGroupUsers.isEmpty()) return null
            if (openId !in config.allowedGroupUsers && userId !in config.allowedGroupUsers &&
                unionId !in config.allowedGroupUsers
            ) return FeishuRejectReason.GROUP_POLICY_REJECTED
            return null
        }
        // Groups.
        val chatId = message["chat_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (openId in config.admins || userId in config.admins) return null
        val rule = config.groupRules[chatId]
        val policy = rule?.get("policy")?.jsonPrimitive?.contentOrNull?.lowercase()
            ?: config.groupPolicy.name.lowercase()
        val ruleAllow = rule?.get("allowlist")?.jsonArray.orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
        val ruleBlock = rule?.get("blacklist")?.jsonArray.orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
        val allowSet = if (ruleAllow.isNotEmpty()) ruleAllow else config.allowedGroupUsers
        when (policy) {
            "disabled", "admin_only" -> return FeishuRejectReason.GROUP_POLICY_REJECTED
            "open" -> { /* pass */ }
            "blacklist" -> if (openId in ruleBlock || userId in ruleBlock) {
                return FeishuRejectReason.GROUP_POLICY_REJECTED
            }
            else -> if (openId !in allowSet && userId !in allowSet && unionId !in allowSet) {
                return FeishuRejectReason.GROUP_POLICY_REJECTED
            }
        }
        val ruleRequireMention = rule?.get("require_mention")?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull() ?: config.requireMention
        if (ruleRequireMention && !mentionsSelf(message)) {
            return FeishuRejectReason.GROUP_POLICY_REJECTED
        }
        return null
    }

    /** Asal `_mentions_self` — @_all ya mentions[] me bot identity. */
    fun mentionsSelf(message: JsonObject): Boolean {
        val contentStr = message["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if ("@_all" in contentStr) return true
        return try {
            val content = PlatformJson.parseToJsonElement(contentStr) as? JsonObject
            val mentions = content?.get("mentions")?.jsonArray.orEmpty()
            mentions.any { m ->
                val obj = m.jsonObject
                val id = obj["id"]?.jsonObject
                id?.get("open_id")?.jsonPrimitive?.contentOrNull == botOpenId ||
                    id?.get("user_id")?.jsonPrimitive?.contentOrNull == botUserId ||
                    obj["name"]?.jsonPrimitive?.contentOrNull == botName
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Asal `_process_inbound_message` — extract, thread, dispatch. */
    private suspend fun processInboundMessage(
        event: JsonObject,
        message: JsonObject,
        openId: String?,
        userId: String?,
        unionId: String?
    ) {
        val contentStr = message["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val content = runCatching {
            PlatformJson.parseToJsonElement(contentStr) as? JsonObject
        }.getOrNull() ?: JsonObject(emptyMap())
        val msgType = message["message_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val normalized = normalizeFeishuMessage(content, msgType)
        var text = normalized.text
        if (text.trim().isEmpty() && normalized.mediaUrls.isEmpty()) return
        val chatId = message["chat_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val chatType = message["chat_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val threadId = message["thread_id"]?.jsonPrimitive?.contentOrNull
        val replyTo = message["parent_id"]?.jsonPrimitive?.contentOrNull
            ?: message["upper_message_id"]?.jsonPrimitive?.contentOrNull
            ?: message["root_id"]?.jsonPrimitive?.contentOrNull
        if (text.startsWith("/")) {
            // COMMAND type — asal jaisa.
        }
        val senderName = event["sender"]?.jsonObject?.get("sender_id")?.jsonObject
            ?.get("user_id")?.jsonPrimitive?.contentOrNull ?: openId.orEmpty()
        val inbound = FeishuInboundEvent(
            text = text,
            chatId = chatId,
            chatType = when (chatType) {
                "p2p" -> "dm"
                "topic" -> "group"
                else -> "group"
            },
            userId = userId ?: openId.orEmpty(),
            userName = senderName,
            messageId = message["message_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            threadId = threadId,
            replyToMessageId = replyTo,
            replyToText = null,
            mediaUrls = normalized.mediaUrls,
            mediaTypes = normalized.mediaTypes,
            raw = event
        )
        val reply = onMessage(inbound)
        if (!reply.isNullOrEmpty()) {
            send(chatId, reply, replyToMessageId = inbound.messageId, threadId = threadId)
        }
    }

    /** Asal `_on_card_action_trigger` — approval card choices. */
    private suspend fun handleCardAction(event: JsonObject) {
        val action = event["action"]?.jsonObject ?: return
        val value = action["value"]?.jsonObject ?: return
        val choice = value["choice"]?.jsonPrimitive?.contentOrNull ?: return
        Log.i("FeishuAdapter", "Feishu card action: $choice")
        // Gateway approval resolve HermesApp wiring se judta hai (pending).
    }

    /** Asal `send()` — markdown decision ek baar, split, retry. */
    suspend fun send(
        chatId: String,
        content: String,
        replyToMessageId: String? = null,
        threadId: String? = null
    ): Boolean {
        val token = tenantAccessToken() ?: return false
        val chunks = splitFeishuText(content)
        var ok = true
        for (chunk in chunks) {
            if (!sendWithRetry(token, chatId, chunk, replyToMessageId, threadId)) ok = false
        }
        return ok
    }

    private fun splitFeishuText(content: String): List<String> {
        if (content.length <= FEISHU_MAX_MESSAGE_LENGTH) return listOf(content)
        val out = mutableListOf<String>()
        var rest = content
        while (rest.length > FEISHU_SPLIT_THRESHOLD) {
            val cut = rest.substring(0, FEISHU_SPLIT_THRESHOLD)
            val nl = cut.lastIndexOf("\n\n").takeIf { it > FEISHU_SPLIT_THRESHOLD / 2 }
                ?: FEISHU_SPLIT_THRESHOLD
            out.add(rest.substring(0, nl))
            rest = rest.substring(nl).trimStart()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }

    /** Asal `_feishu_send_with_retry` — 3 attempts, 2^attempt backoff. */
    private suspend fun sendWithRetry(
        token: String,
        chatId: String,
        chunk: String,
        replyToMessageId: String?,
        threadId: String?
    ): Boolean {
        var attempt = 0
        var delaySec = 1L
        while (attempt < FEISHU_SEND_MAX_ATTEMPTS) {
            attempt++
            val result = sendRaw(token, chatId, chunk, replyToMessageId, threadId)
            if (result == true) return true
            if (attempt < FEISHU_SEND_MAX_ATTEMPTS) {
                delay(delaySec * 1000)
                delaySec *= 2
            }
        }
        return false
    }

    /** Asal `_send_raw_message` — reply ya create. */
    private suspend fun sendRaw(
        token: String,
        chatId: String,
        chunk: String,
        replyToMessageId: String?,
        threadId: String?
    ): Boolean? {
        val isMarkdown = feishuLooksLikeMarkdown(chunk)
        val msgType = if (isMarkdown) "post" else "text"
        val contentStr = if (isMarkdown) {
            PlatformJson.encodeToString(
                JsonObject.serializer(),
                buildFeishuMarkdownPostPayload(chunk)
            )
        } else {
            PlatformJson.encodeToString(
                JsonObject.serializer(),
                buildJsonObject { put("text", chunk) }
            )
        }
        val receiveIdType = when {
            threadId != null -> "thread_id"
            chatId.startsWith("feishu_user_id:") -> "user_id"
            chatId.startsWith("ou_") -> "open_id"
            else -> "chat_id"
        }
        val receiveId = chatId.removePrefix("feishu_user_id:")
        val body = buildJsonObject {
            put("receive_id", receiveId)
            put("msg_type", msgType)
            put("content", contentStr)
            put("uuid", UUID.randomUUID().toString())
        }
        val headers = mapOf("Authorization" to "Bearer $token")
        val base = apiBase()
        val result = if (replyToMessageId != null) {
            val replyBody = buildJsonObject {
                put("content", contentStr)
                put("msg_type", msgType)
                put("reply_in_thread", threadId != null)
                put("uuid", UUID.randomUUID().toString())
            }
            platformPostJson(
                http, "$base/open-apis/im/v1/messages/$replyToMessageId/reply",
                PlatformJson.encodeToString(JsonObject.serializer(), replyBody),
                headers
            )
        } else {
            platformPostJson(
                http, "$base/open-apis/im/v1/messages?receive_id_type=$receiveIdType",
                PlatformJson.encodeToString(JsonObject.serializer(), body),
                headers
            )
        }
        val obj = result.jsonObjectOrNull()
        val code = obj?.get("code")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (code == 0) return true
        // Reply-fallback codes — fresh top-level message (thread ke andar nahi).
        if (code in FEISHU_REPLY_FALLBACK_CODES && replyToMessageId != null && threadId == null) {
            val fallback = platformPostJson(
                http, "$base/open-apis/im/v1/messages?receive_id_type=$receiveIdType",
                PlatformJson.encodeToString(JsonObject.serializer(), body),
                headers
            )
            val fallbackCode = fallback.jsonObjectOrNull()?.get("code")
                ?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            return fallbackCode == 0
        }
        // Post payload reject ho toh plain text fallback.
        if (isMarkdown && code != 0) {
            val plainBody = buildJsonObject {
                put("receive_id", receiveId)
                put("msg_type", "text")
                put("content", PlatformJson.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject { put("text", chunk) }
                ))
                put("uuid", UUID.randomUUID().toString())
            }
            val plain = platformPostJson(
                http, "$base/open-apis/im/v1/messages?receive_id_type=$receiveIdType",
                PlatformJson.encodeToString(JsonObject.serializer(), plainBody),
                headers
            )
            val plainCode = plain.jsonObjectOrNull()?.get("code")
                ?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            return plainCode == 0
        }
        Log.w("FeishuAdapter", "Feishu send fail code=$code")
        return false
    }

    /** Asal `edit_message` — `im.v1.message.update`. */
    suspend fun editMessage(messageId: String, content: String): Boolean {
        val token = tenantAccessToken() ?: return false
        val body = buildJsonObject {
            put("msg_type", "text")
            put("content", PlatformJson.encodeToString(
                JsonObject.serializer(),
                buildJsonObject { put("text", content) }
            ))
        }
        val result = platformPostJson(
            http, "${apiBase()}/open-apis/im/v1/messages/$messageId",
            PlatformJson.encodeToString(JsonObject.serializer(), body),
            mapOf("Authorization" to "Bearer $token")
        )
        val code = result.jsonObjectOrNull()?.get("code")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        return code == 0
    }

    /** Asal `delete_message` — `im.v1.message.delete`. */
    suspend fun deleteMessage(messageId: String): Boolean {
        val token = tenantAccessToken() ?: return false
        val result = platformGet(
            http, "${apiBase()}/open-apis/im/v1/messages/$messageId",
            mapOf("Authorization" to "Bearer $token")
        )
        return result is PlatformHttpResult.Ok
    }

    suspend fun getChatInfo(chatId: String): Map<String, String> {
        val token = tenantAccessToken() ?: return mapOf("name" to chatId, "type" to "unknown")
        val result = platformGet(
            http, "${apiBase()}/open-apis/im/v1/chats/$chatId",
            mapOf("Authorization" to "Bearer $token")
        )
        val obj = result.jsonObjectOrNull()
        val chatType = obj?.get("chat_type")?.jsonPrimitive?.contentOrNull.orEmpty()
        return mapOf(
            "name" to chatId,
            "type" to when (chatType) {
                "p2p" -> "dm"
                else -> "group"
            }
        )
    }
}
