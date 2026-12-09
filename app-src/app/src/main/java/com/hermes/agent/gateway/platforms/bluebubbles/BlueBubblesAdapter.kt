package com.hermes.agent.gateway.platforms.bluebubbles

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.constantTimeEquals
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.splitTextChunks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.UUID

// BlueBubbles adapter — asal `gateway/platforms/bluebubbles.py`
// (`BlueBubblesAdapter`, 611 lines) ka Android roop.
//
// Android form (dobara, kyunki yahi sabse badi baat hai): yeh
// Mac par chalne wale BlueBubbles server ka CLIENT hai. Phone par
// koi iMessage stack nahi, koi listening socket nahi —
//  - Outbound: Mac server ki REST API (`/api/v1/...`, OkHttp).
//  - Inbound: Mac server is phone ke webhook URL par POST karta
//    hai; HermesApiServer woh POST `handleWebhook` ko deta hai
//    (Telegram ke `handleWebhookUpdate` jaisa). Phone ka public
//    endpoint nahi hota, isliye Mac ko phone ka LAN IP / gateway
//    URL dena padta hai (webhook_host wahi rakho).
//  - Webhook registration: adapter khud server ko apna URL
//    register karta hai (`/api/v1/webhook`), crash ke baad
//    duplicate se bachne ke liye pehle dhoondhta hai.
//
// Asal ke mutabiq:
//  - `connect()`: ping + server/info (private_api / helper_connected),
//    phir webhook register.
//  - `send()`: paragraph-wise bubbles, har paragraph 4000 par
//    chunk; reply sirf private API + helper se.
//  - Typing/read: sirf private API + helper se, warna chup-chaap no-op.
//  - Tapbacks + apne (isFromMe) messages ignore.
//  - Group mention gate attachment download SE PEHLE lagta hai.
//  - Password query param me jata hai (server header nahi leta);
//    log me password kabhi nahi.

// ---- Connection state (asal `_mark_connected` / `_mark_disconnected`) ----

/** Adapter haal — gateway ko dikhta hai (Telegram jaisa). */
enum class BlueBubblesConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/** Auth faisla — asal chain ka aakhri sach (TelegramAuthDecision jaisa). */
sealed class BlueBubblesAuthDecision {
    /** Bol sakta hai. */
    object Allowed : BlueBubblesAuthDecision()
    /** Nahi bol sakta — gateway pairing ke liye DM aage badhega. */
    object Denied : BlueBubblesAuthDecision()
    /** Koi allowlist nahi — pairing wale DM ko aage jaane do. */
    object PassThroughForPairing : BlueBubblesAuthDecision()
}

/**
 * `BLUEBUBBLES_ALLOWED_USERS` faisla — `*` matlab sab; khaali
 * matlab koi allowlist nahi (null). Asal `_env_allowlist_decision`.
 */
fun blueBubblesAllowlistDecision(allowedUsersCsv: String?, userId: String): Boolean? {
    val csv = allowedUsersCsv?.trim().orEmpty()
    if (csv.isEmpty()) return null
    val allowed = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    return "*" in allowed || userId in allowed
}

/**
 * Ek user ke liye auth faisla — asal gateway allowlist kram ka
 * adapter hissa (Telegram ke `telegramAuthorizeUser` jaisa).
 * Poora faisla HermesApp `MessagingAuthorizer` (platform
 * `bluebubbles`, allowlist env `BLUEBUBBLES_ALLOWED_USERS`,
 * pairing store) se bhi hota hai — yeh adapter-level gate hai.
 *
 * `unauthorizedDmBehavior` na do toh gateway wala niyam lagta
 * hai: allowlist set ho toh `ignore` (anjaan mana), na ho toh
 * `pair` (pairing handshake ke liye aage badho).
 */
fun blueBubblesAuthorizeUser(
    userId: String?,
    chatType: String,
    allowedUsersCsv: String? = null,
    allowAllUsers: Boolean = false,
    unauthorizedDmBehavior: String? = null
): BlueBubblesAuthDecision {
    if (userId.isNullOrBlank()) return BlueBubblesAuthDecision.Allowed // pehchan nahi — gating par chhodo
    if (allowAllUsers) return BlueBubblesAuthDecision.Allowed
    val behavior = unauthorizedDmBehavior?.lowercase()
        ?: if (!allowedUsersCsv.isNullOrBlank()) "ignore" else "pair"
    val envDecision = blueBubblesAllowlistDecision(allowedUsersCsv, userId)
    if (envDecision == null) {
        // Koi allowlist nahi — pairing wale DM ko aage jaane do.
        return if (chatType == "dm" && behavior in setOf("pair", "decline")) {
            BlueBubblesAuthDecision.PassThroughForPairing
        } else {
            BlueBubblesAuthDecision.Allowed
        }
    }
    if (envDecision) return BlueBubblesAuthDecision.Allowed
    if (chatType == "dm" && behavior in setOf("pair", "decline")) {
        return BlueBubblesAuthDecision.PassThroughForPairing
    }
    return BlueBubblesAuthDecision.Denied
}

/** Chat info — asal `get_chat_info` ka `{name, type, ...}` roop. */
data class BlueBubblesChatInfo(
    val name: String,
    val type: String,
    val participants: List<String> = emptyList()
)

/** Asal `check_bluebubbles_requirements` — Android par OkHttp hamesha hai. */
fun checkBlueBubblesRequirements(): Boolean = true

/**
 * BlueBubbles adapter.
 *
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation(sessionId, text)` se jodta hai aur
 *   `TurnResult.finalMessage.content` wapas deta hai). Null matlab
 *   jawab nahi (observed-only message).
 * @param httpClient custom OkHttp — null = default client.
 */
class BlueBubblesAdapter(
    private val config: BlueBubblesAdapterConfig,
    private val onMessage: suspend (BlueBubblesInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient(
        connectSeconds = BLUEBUBBLES_API_TIMEOUT_SECONDS,
        readSeconds = BLUEBUBBLES_API_TIMEOUT_SECONDS
    )
    private var client: BlueBubblesClient? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var state: BlueBubblesConnectionState = BlueBubblesConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    /** Asal `_private_api_enabled` — server/info se. */
    @Volatile var privateApiEnabled: Boolean = false
        private set

    /** Asal `_helper_connected` — server/info se. */
    @Volatile var helperConnected: Boolean = false
        private set

    /** Asal `_mention_patterns` — compiled wake words. */
    private val mentionPatterns: List<Regex> =
        compileBlueBubblesMentionPatterns(
            config.mentionPatterns.ifEmpty { null }
        )

    /** Asal `_guid_cache` — LRU, cap 500 (target → chat GUID). */
    private val guidCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean =
            size > BLUEBUBBLES_GUID_CACHE_SIZE
    }
    private val guidCacheLock = Any()

    /** Inbound dedup — webhook retry se dobara message na aaye. */
    private val dedup = PlatformDedup(maxSize = 1000, ttlSeconds = 24 * 60 * 60)

    /** Config webhook path — routes seam ke liye. */
    fun webhookPath(): String = config.webhookPath

    /** Config server URL — health payload ke liye. */
    fun serverUrl(): String = config.serverUrl

    /** Config — HermesApp wiring / tests ke liye. */
    fun adapterConfig(): BlueBubblesAdapterConfig = config

    // -- Lifecycle ------------------------------------------------------

    /**
     * Asal `connect()` — server URL + password LAZMI (fail-closed);
     * ping + server/info; phir webhook register. Local listener
     * Android par NAHI khulta (house rule) — inbound HermesApiServer
     * route se `handleWebhook` me aata hai.
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        state = BlueBubblesConnectionState.CONNECTING
        val serverUrl = normalizeBlueBubblesServerUrl(config.serverUrl)
        if (serverUrl.isEmpty() || config.password.isBlank()) {
            setFatal("missing_credentials", "BLUEBUBBLES_SERVER_URL and BLUEBUBBLES_PASSWORD are required", retryable = false)
            return false
        }
        val bbClient = BlueBubblesClient(serverUrl, config.password, http)
        client = bbClient
        try {
            if (!bbClient.ping()) {
                Log.e("BlueBubbles", "cannot reach server at ${blueBubblesSafeUrlForLog(serverUrl)}")
                closeClient()
                state = BlueBubblesConnectionState.DISCONNECTED
                return false
            }
            val info = bbClient.fetchServerInfo()
            privateApiEnabled = info.privateApiEnabled
            helperConnected = info.helperConnected
            Log.w(
                "BlueBubbles",
                "connected to ${blueBubblesSafeUrlForLog(serverUrl)} " +
                    "(private_api=$privateApiEnabled, helper=$helperConnected)"
            )
        } catch (e: Exception) {
            Log.e("BlueBubbles", "cannot reach server at ${blueBubblesSafeUrlForLog(serverUrl)}: ${redactBlueBubblesLog(e.message ?: e.javaClass.simpleName)}")
            closeClient()
            state = BlueBubblesConnectionState.DISCONNECTED
            return false
        }
        state = BlueBubblesConnectionState.CONNECTED
        registerWebhook()
        // Plugin-registered native handlers — Android form me pending
        // (HermesApp wiring; asal `_wire_plugin_handlers`).
        return true
    }

    /** Asal `disconnect()` — webhook unregister, client band. */
    suspend fun disconnect() {
        runCatching { unregisterWebhook() }
        closeClient()
        state = BlueBubblesConnectionState.DISCONNECTED
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        scope.cancel()
    }

    private fun closeClient() {
        client = null
    }

    private fun setFatal(code: String, message: String, retryable: Boolean) {
        fatalError = "$code: $message"
        if (!retryable) state = BlueBubblesConnectionState.FATAL
        Log.e("BlueBubbles", "Fatal [$code]: $message")
    }

    // -- Webhook URL / registration (asal `_webhook_url`, `_register_webhook`) ----

    /**
     * Asal `_webhook_url` — local bind → localhost; shared-listener
     * mode (`/p/<profile>/...`) Android par pending wiring hai, isliye
     * yaha seedha URL banta hai. Mac ko phone tak pahunchna hai, toh
     * webhook_host me phone ka LAN IP rakho (127.0.0.1 sirf usi
     * Mac par chalne wale server ke liye kaam karega).
     */
    val webhookUrl: String
        get() {
            val localHosts = setOf("0.0.0.0", "127.0.0.1", "localhost", "::")
            val host = if (config.webhookHost in localHosts) "localhost" else config.webhookHost
            return "http://$host:${config.webhookPort}${config.webhookPath}"
        }

    /** Asal `_webhook_register_url` — password query param me (server header nahi leta). */
    val webhookRegisterUrl: String
        get() = if (config.password.isBlank()) webhookUrl
        else "$webhookUrl?password=" + URLEncoder.encode(config.password, "UTF-8")

    /** Log ke liye — password ki jagah `***`. */
    val webhookRegisterUrlForLog: String
        get() = if (config.password.isBlank()) webhookUrl else "$webhookUrl?password=***"

    /** Asal `_find_registered_webhooks` — is URL wali entries dhoondho. */
    private suspend fun findRegisteredWebhooks(url: String): List<BlueBubblesWebhookEntry> {
        val bbClient = client ?: return emptyList()
        return bbClient.listWebhooks().filter { it.url == url }
    }

    /**
     * Asal `_register_webhook` — pehle se registered ho toh reuse
     * (crash ke baad duplicate na bane); warna POST /api/v1/webhook
     * `{url, events: [new-message, updated-message]}`.
     */
    suspend fun registerWebhook(): Boolean {
        val bbClient = client ?: return false
        val url = webhookRegisterUrl
        if (findRegisteredWebhooks(url).isNotEmpty()) {
            Log.w("BlueBubbles", "webhook already registered: $webhookRegisterUrlForLog")
            return true
        }
        return try {
            val res = bbClient.apiPost(
                "/api/v1/webhook",
                buildJsonObject {
                    put("url", url)
                    put(
                        "events",
                        kotlinx.serialization.json.buildJsonArray {
                            add(JsonPrimitive("new-message"))
                            add(JsonPrimitive("updated-message"))
                        }
                    )
                }
            )
            val status = res["status"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 200
            if (status in 200..299) {
                Log.w("BlueBubbles", "webhook registered with server: $webhookRegisterUrlForLog")
                true
            } else {
                Log.w("BlueBubbles", "webhook registration returned status $status: ${res["message"]?.jsonPrimitive?.contentOrNull}")
                false
            }
        } catch (e: Exception) {
            Log.w("BlueBubbles", "failed to register webhook with server: ${redactBlueBubblesLog(e.message ?: e.javaClass.simpleName)}")
            false
        }
    }

    /** Asal `_unregister_webhook` — is URL wali saari registrations hatao. */
    suspend fun unregisterWebhook(): Boolean {
        val bbClient = client ?: return false
        var removed = false
        try {
            for (entry in findRegisteredWebhooks(webhookRegisterUrl)) {
                val id = entry.id ?: continue
                bbClient.apiJson("DELETE", "/api/v1/webhook/${URLEncoder.encode(id, "UTF-8")}")
                removed = true
            }
            if (removed) Log.w("BlueBubbles", "webhook unregistered: $webhookRegisterUrlForLog")
        } catch (e: Exception) {
            Log.w("BlueBubbles", "failed to unregister webhook (non-critical): ${redactBlueBubblesLog(e.message ?: e.javaClass.simpleName)}")
        }
        return removed
    }

    // -- Chat GUID resolution (asal `_resolve_chat_guid`) ----

    /**
     * Asal `_resolve_chat_guid` — email/phone ko chat GUID banao.
     * Raw `a;-;b` GUID seedha pass-through. Sirf `chatIdentifier` /
     * `identifier` se strict match — participant membership fallback
     * NAHI hai (wahi contact DM aur group dono me ho sakta hai; galat
     * thread me reply leak hoga — asal #24157). Pehle 100 chats hi
     * dekhe jate hain (asal: ek page, limit 100, offset 0).
     */
    suspend fun resolveChatGuid(target: String): String? {
        val clean = target.trim()
        if (clean.isEmpty()) return null
        if (";" in clean) return clean
        synchronized(guidCacheLock) {
            guidCache[clean]?.let { return it }
        }
        val bbClient = client ?: return null
        return try {
            val payload = bbClient.apiPost(
                "/api/v1/chat/query",
                buildJsonObject {
                    put("limit", 100)
                    put("offset", 0)
                }
            )
            val chats = (payload["data"] as? JsonArray) ?: return null
            for (chatEl in chats) {
                val chat = chatEl as? JsonObject ?: continue
                val identifier = chat.blueBubblesString("chatIdentifier")
                    ?: chat.blueBubblesString("identifier")
                    ?: continue
                if (identifier != clean) continue
                val guid = chat.blueBubblesString("guid") ?: chat.blueBubblesString("chatGuid")
                if (guid != null) {
                    synchronized(guidCacheLock) { guidCache[clean] = guid }
                }
                return guid
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    /** Asal `_create_chat_for_handle` — pehla message bhejkar naya chat banao. */
    private suspend fun createChatForHandle(address: String, message: String): BlueBubblesSendOutcome {
        val bbClient = client ?: return BlueBubblesSendOutcome.failed("Not connected")
        return bbClient.postMessage(
            "/api/v1/chat/new",
            buildJsonObject {
                put(
                    "addresses",
                    kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive(address)) }
                )
                put("message", message)
                put("tempGuid", tempGuid())
            }
        )
    }

    /** Asal `_temp_guid` — `temp-<epoch seconds>`. */
    private fun tempGuid(): String = "temp-${System.currentTimeMillis() / 1000.0}"

    // -- Text sending (asal `send`) ----

    /** Asal `format_message` — markdown hatao, link targets rakho. */
    fun formatMessage(content: String): String = stripMarkdownForIMessage(content)

    /**
     * Asal `truncate_message` — base splitter minus `(1/3)` suffix
     * (iMessage bubbles khud flow karte hain).
     */
    fun chunkText(content: String, maxLength: Int = BLUEBUBBLES_MAX_TEXT_LENGTH): List<String> {
        if (content.length <= maxLength) return listOf(content)
        return splitTextChunks(content, maxLength).map { stripBlueBubblesPaginationSuffix(it) }
    }

    /**
     * Asal `send` — har paragraph apna bubble; lamba paragraph
     * chunk. Har chunk ke liye GUID resolve; na mile aur address
     * (email / +phone) + private API ho toh pehle chunk se naya
     * chat banao aur wahi return karo (asal: baaki chunks us call
     * me nahi bheje jate). Reply sirf private API + helper se
     * (`method=private-api`, `selectedMessageGuid`, `partIndex=0`).
     */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): BlueBubblesSendOutcome {
        val text = formatMessage(content)
        if (text.isBlank()) {
            return BlueBubblesSendOutcome.failed("BlueBubbles send requires text")
        }
        val paragraphs = text.split(Regex("""\n\s*\n"""))
            .map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf(text) }
        val chunks = paragraphs.flatMap { para ->
            if (para.length <= BLUEBUBBLES_MAX_TEXT_LENGTH) listOf(para)
            else chunkText(para, BLUEBUBBLES_MAX_TEXT_LENGTH)
        }
        var last = BlueBubblesSendOutcome(success = true)
        for (chunk in chunks) {
            val guid = resolveChatGuid(chatId)
            if (guid == null) {
                if (privateApiEnabled && isBlueBubblesAddressTarget(chatId)) {
                    return createChatForHandle(chatId, chunk)
                }
                return BlueBubblesSendOutcome.failed("BlueBubbles chat not found for target: $chatId")
            }
            val payload = buildJsonObject {
                put("chatGuid", guid)
                put("tempGuid", tempGuid())
                put("message", chunk)
                if (replyTo != null && privateApiEnabled && helperConnected) {
                    put("method", "private-api")
                    put("selectedMessageGuid", replyTo)
                    put("partIndex", 0)
                }
            }
            val posted = postMessage("/api/v1/message/text", payload)
            last = posted
            if (!posted.success) return posted
        }
        return last
    }

    /** Asal `_post_message` — POST karke SendResult banao. */
    private suspend fun postMessage(path: String, payload: JsonObject): BlueBubblesSendOutcome {
        val bbClient = client ?: return BlueBubblesSendOutcome.failed("Not connected")
        return bbClient.postMessage(path, payload)
    }

    // -- Media sending (asal `_send_attachment` + send_* family) ----

    /**
     * Asal `_send_attachment` — multipart upload; caption ho toh
     * baad me text bhejo. Voice note ho toh `isAudioMessage=true`.
     */
    suspend fun sendAttachment(
        chatId: String,
        file: File,
        fileName: String? = null,
        caption: String? = null,
        isAudioMessage: Boolean = false
    ): BlueBubblesSendOutcome {
        val bbClient = client ?: return BlueBubblesSendOutcome.failed("Not connected")
        if (!file.isFile) {
            return BlueBubblesSendOutcome.failed("File not found: ${file.path}")
        }
        val guid = resolveChatGuid(chatId)
            ?: return BlueBubblesSendOutcome.failed("Chat not found: $chatId")
        val fname = fileName ?: file.name
        val result = bbClient.postAttachment(
            chatGuid = guid,
            file = file,
            fileName = fname,
            isAudioMessage = isAudioMessage,
            tempGuid = UUID.randomUUID().toString().replace("-", "")
        )
        if (result.success && !caption.isNullOrBlank()) {
            send(chatId, caption)
        }
        return result
    }

    /**
     * Asal `send_image` — URL se download karke bhejo; download
     * fail ho toh base fallback (yaha: galti wapas).
     */
    suspend fun sendImage(
        chatId: String,
        imageUrl: String,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): BlueBubblesSendOutcome {
        val file = downloadUrlToCache(imageUrl, "img")
            ?: return BlueBubblesSendOutcome.failed("BlueBubbles: could not download image: $imageUrl")
        return sendAttachment(chatId, file, caption = caption)
    }

    /** Asal `send_image_file`. */
    suspend fun sendImageFile(
        chatId: String,
        imagePath: String,
        caption: String? = null,
        replyTo: String? = null
    ): BlueBubblesSendOutcome =
        sendAttachment(chatId, File(imagePath), caption = caption)

    /** Asal `send_voice` — audio message bubble. */
    suspend fun sendVoice(
        chatId: String,
        audioPath: String,
        caption: String? = null,
        replyTo: String? = null
    ): BlueBubblesSendOutcome =
        sendAttachment(chatId, File(audioPath), caption = caption, isAudioMessage = true)

    /** Asal `send_video`. */
    suspend fun sendVideo(
        chatId: String,
        videoPath: String,
        caption: String? = null,
        replyTo: String? = null
    ): BlueBubblesSendOutcome =
        sendAttachment(chatId, File(videoPath), caption = caption)

    /** Asal `send_document`. */
    suspend fun sendDocument(
        chatId: String,
        filePath: String,
        caption: String? = null,
        fileName: String? = null,
        replyTo: String? = null
    ): BlueBubblesSendOutcome =
        sendAttachment(chatId, File(filePath), fileName = fileName, caption = caption)

    /** Asal `send_animation` — GIF bhi image raaste se. */
    suspend fun sendAnimation(
        chatId: String,
        animationUrl: String,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): BlueBubblesSendOutcome = sendImage(chatId, animationUrl, caption, replyTo, metadata)

    /**
     * URL se file download karke cache dir me likho (asal
     * `cache_image_from_url` ka Android roop). 128 MiB cap (asal
     * `DEFAULT_INBOUND_MEDIA_MAX_BYTES`); cache dir na ho toh null.
     */
    private suspend fun downloadUrlToCache(url: String, prefix: String): File? {
        val dir = config.mediaCacheDir ?: return null
        return try {
            val req = Request.Builder().url(url).get()
                .header("User-Agent", "Mozilla/5.0 (compatible; HermesAgent/1.0)")
                .build()
            val maxBytes = 128 * 1024 * 1024L
            val bytes = http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                val declared = resp.header("Content-Length")?.toLongOrNull()
                if (declared != null && declared > maxBytes) return null
                val stream = body.byteStream()
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            val ext = when {
                blueBubblesLooksLikeImage(bytes) -> blueBubblesImageExt(
                    when {
                        bytes.size >= 8 && bytes[0] == 0x89.toByte() -> "image/png"
                        bytes.size >= 3 && bytes[0] == 0xFF.toByte() -> "image/jpeg"
                        else -> "image/jpeg"
                    }
                )
                else -> ".bin"
            }
            dir.mkdirs()
            val dest = File(dir, "${prefix}_${UUID.randomUUID().toString().take(12)}$ext")
            dest.writeBytes(bytes)
            dest
        } catch (e: Exception) {
            null
        }
    }

    // -- Typing / read receipts (asal: private API only) ----

    /**
     * Asal `_private_api_chat_call` — private API + helper band ho
     * toh call hoti hi nahi (false). Typing/read usi par chalte hain.
     */
    private suspend fun privateApiChatCall(chatId: String, action: String, method: String): Boolean {
        if (!privateApiEnabled || !helperConnected) return false
        val bbClient = client ?: return false
        val guid = resolveChatGuid(chatId) ?: return false
        return bbClient.privateApiChatCall(guid, action, method)
    }

    /** Asal `send_typing`. */
    suspend fun sendTyping(chatId: String, metadata: Map<String, Any?>? = null) {
        privateApiChatCall(chatId, "typing", "POST")
    }

    /** Asal `stop_typing`. */
    suspend fun stopTyping(chatId: String) {
        privateApiChatCall(chatId, "typing", "DELETE")
    }

    /** Asal `mark_read` — aane wale message par fire-and-forget. */
    suspend fun markRead(chatId: String): Boolean =
        privateApiChatCall(chatId, "read", "POST")

    // -- Chat info (asal `get_chat_info`) ----

    /**
     * Asal `get_chat_info` — `;+;` matlab group; GUID resolve karke
     * `/api/v1/chat/{guid}?with=participants` se naam + participants.
     */
    suspend fun getChatInfo(chatId: String): BlueBubblesChatInfo {
        val isGroup = ";+;" in (chatId)
        var info = BlueBubblesChatInfo(name = chatId, type = if (isGroup) "group" else "dm")
        try {
            val guid = resolveChatGuid(chatId)
            val bbClient = client
            if (guid != null && bbClient != null) {
                val res = bbClient.apiGet(
                    "/api/v1/chat/${URLEncoder.encode(guid, "UTF-8")}?with=participants"
                )
                val data = (res["data"] as? JsonObject) ?: buildJsonObject {}
                val name = data.blueBubblesString("displayName")
                    ?: data.blueBubblesString("chatIdentifier")
                    ?: chatId
                val participants = (data["participants"] as? JsonArray)?.mapNotNull { item ->
                    (item as? JsonObject)?.blueBubblesString("address")?.takeIf { it.isNotBlank() }
                } ?: emptyList()
                info = BlueBubblesChatInfo(
                    name = name,
                    type = if (isGroup) "group" else "dm",
                    participants = participants
                )
            }
        } catch (e: Exception) {
            // Asal `suppress(Exception)` — naam/type fallback rehta hai.
        }
        return info
    }

    // -- Inbound attachment downloading (asal `_download_attachment`) ----

    /**
     * Asal `_download_attachment` — REST se bytes, mime se closed
     * ext map, cache dir me likho; local path ya null. Image ho aur
     * magic bytes na mile toh null (asal `cache_image_from_bytes`
     * ValueError). Cache dir na ho toh download skip (null).
     */
    suspend fun downloadAttachment(
        attGuid: String,
        attMeta: BlueBubblesAttachmentMeta
    ): String? {
        val bbClient = client ?: return null
        val dir = config.mediaCacheDir ?: return null
        return try {
            val data = bbClient.downloadAttachment(attGuid) ?: return null
            val mime = attMeta.mimeType.lowercase()
            val (prefix, ext) = when {
                mime.startsWith("image/") -> {
                    if (!blueBubblesLooksLikeImage(data)) return null
                    "img" to blueBubblesImageExt(mime)
                }
                mime.startsWith("audio/") -> "audio" to blueBubblesAudioExt(mime)
                mime.startsWith("video/") -> {
                    val videoExt = when (mime) {
                        "video/mp4" -> ".mp4"
                        "video/quicktime" -> ".mov"
                        "video/webm" -> ".webm"
                        else -> ".mp4"
                    }
                    "video" to videoExt
                }
                else -> {
                    val name = blueBubblesDocumentName(attMeta.transferName, attGuid)
                    val docExt = File(name).extension.let { if (it.isNotEmpty()) ".$it" else ".bin" }
                    "document" to docExt
                }
            }
            dir.mkdirs()
            val dest = File(dir, "${prefix}_${UUID.randomUUID().toString().take(12)}$ext")
            dest.writeBytes(data)
            dest.absolutePath
        } catch (e: Exception) {
            Log.w("BlueBubbles", "failed to download attachment ${redactBlueBubblesLog(attGuid)}: ${redactBlueBubblesLog(e.message ?: e.javaClass.simpleName)}")
            null
        }
    }

    // -- Webhook handling (asal `_handle_webhook`) ----

    /**
     * Inbound webhook — HermesApiServer route se aata hai. Wapas
     * `(HTTP status, body)` — route seedha HTTP response banata hai.
     *
     * Kram asal jaisa:
     *  1. Body cap (1 MiB) + token auth (query password/guid ya
     *     header; password khaali ho toh fail-closed: sab mana).
     *  2. Non-message event → `ok` ack (200).
     *  3. Apna message / tapback → `ok` ack (ignore).
     *  4. Group mention gate — attachment download SE PEHLE.
     *  5. Attachments download → normalized event → dedup → agent.
     *  6. Read receipt fire-and-forget.
     */
    suspend fun handleWebhook(
        rawBody: ByteArray,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, String> {
        if (rawBody.size > BLUEBUBBLES_WEBHOOK_MAX_BODY_BYTES) {
            return 400 to """{"error":"invalid payload"}"""
        }
        // Auth — asal `_webhook_token` vs password; constant-time compare.
        val token = blueBubblesWebhookToken(query, headers)
        val password = config.password
        val authorized = password.isNotBlank() && token != null &&
            constantTimeEquals(
                token.toByteArray(Charsets.UTF_8),
                password.toByteArray(Charsets.UTF_8)
            )
        if (!authorized) {
            return 401 to """{"error":"unauthorized"}"""
        }
        val payload = try {
            parseBlueBubblesWebhookBody(rawBody)
        } catch (e: Exception) {
            Log.e("BlueBubbles", "webhook parse error: ${redactBlueBubblesLog(e.message ?: e.javaClass.simpleName)}")
            return 400 to """{"error":"invalid payload"}"""
        }
        val eventType = blueBubblesEventType(payload)
        if (eventType.isNotEmpty() && eventType !in BLUEBUBBLES_MESSAGE_EVENTS) {
            return 200 to "ok"
        }
        val record = extractBlueBubblesPayloadRecord(payload) ?: buildJsonObject {}
        if (isBlueBubblesFromMe(record)) return 200 to "ok"
        if (isBlueBubblesTapback(record)) return 200 to "ok"
        var text = blueBubblesRecordText(record)
        val resolved = resolveBlueBubblesChatAndSender(payload, record)
        val chatGuid = resolved.chatGuid
        val chatIdentifier = resolved.chatIdentifier
        val sender = resolved.sender
        val sessionChatId = chatGuid ?: chatIdentifier
        val isGroup = isBlueBubblesGroup(record, chatGuid)
        // Mention gate — attachment download SE PEHLE (asal comment).
        if (isGroup && config.requireMention) {
            if (!blueBubblesMatchesMentionPatterns(text, mentionPatterns)) {
                Log.w("BlueBubbles", "ignoring group message (require_mention=true, no mention pattern matched)")
                return 200 to "ok"
            }
            text = cleanBlueBubblesMentionText(text, mentionPatterns)
        }
        val attachments = blueBubblesRecordAttachments(record)
        val mediaPaths = mutableListOf<String>()
        val mediaTypes = mutableListOf<String>()
        for (att in attachments) {
            val cached = downloadAttachment(att.guid, att)
            if (cached == null) continue
            mediaPaths.add(cached)
            mediaTypes.add(att.mimeType)
        }
        val msgType = classifyBlueBubblesAttachments(attachments, mediaPaths)
        if (text.isEmpty() && mediaPaths.isNotEmpty()) text = "(attachment)"
        if (sender.isNullOrEmpty() || (chatGuid == null && chatIdentifier == null) || text.isEmpty()) {
            return 400 to """{"error":"missing message fields"}"""
        }
        val sessionId = sessionChatId ?: sender
        val source = BlueBubblesSource(
            chatId = sessionId,
            chatName = chatIdentifier ?: sender,
            chatType = if (isGroup) "group" else "dm",
            userId = sender,
            userName = sender,
            chatIdAlt = chatIdentifier,
            messageId = blueBubblesFirstValue(
                record.blueBubblesString("guid"),
                record.blueBubblesString("messageGuid"),
                record.blueBubblesString("id")
            )
        )
        val finalType = if (msgType == BlueBubblesInboundType.TEXT && text.trimStart().startsWith("/")) {
            BlueBubblesInboundType.COMMAND
        } else {
            msgType
        }
        val event = BlueBubblesInboundEvent(
            text = text,
            type = finalType,
            source = source,
            messageId = source.messageId,
            mediaPaths = mediaPaths,
            mediaTypes = mediaTypes,
            replyToMessageId = blueBubblesFirstValue(
                record.blueBubblesString("threadOriginatorGuid"),
                record.blueBubblesString("associatedMessageGuid")
            ),
            rawMessage = payload
        )
        // Auth — pehle, agent se pehle (Telegram jaisa).
        val auth = blueBubblesAuthorizeUser(
            userId = sender,
            chatType = source.chatType,
            allowedUsersCsv = config.allowedUsersCsv,
            allowAllUsers = config.allowAllUsers
        )
        if (auth == BlueBubblesAuthDecision.Denied) {
            Log.w("BlueBubbles", "Blocked user ${redactBlueBubblesLog(sender)} (chat ${redactBlueBubblesLog(sessionId)})")
            return 200 to "ok"
        }
        // Dedup — webhook retry dobara na aaye.
        val dedupKey = event.messageId
        if (dedupKey != null && !dedup.remember(dedupKey)) {
            return 200 to "ok"
        }
        // Fire-and-forget dispatch (asal `asyncio.create_task(handle_message)`).
        scope.launch { dispatchToAgent(event) }
        if (config.sendReadReceipts && sessionChatId != null) {
            scope.launch { markRead(sessionChatId) }
        }
        return 200 to "ok"
    }

    /**
     * Agent ko dispatch karo aur jawab wapas bhejo — Telegram ke
     * `dispatchToAgent` jaisa (typing pehle, phir turn, phir reply;
     * reply anchor = triggering message id).
     */
    private suspend fun dispatchToAgent(event: BlueBubblesInboundEvent) {
        runCatching { sendTyping(event.source.chatId) }
        val reply = runCatching { onMessage(event) }.getOrNull()
        if (reply.isNullOrBlank()) return
        val result = send(
            chatId = event.source.chatId,
            content = reply,
            replyTo = event.messageId
        )
        if (!result.success) {
            Log.w("BlueBubbles", "Jawab bhejna fail (chat ${redactBlueBubblesLog(event.source.chatId)}): ${result.error}")
        }
    }

    /** Home channel par message — asal `*_HOME_CHANNEL` jaisa. */
    suspend fun sendToHomeChannel(content: String): BlueBubblesSendOutcome {
        val home = config.homeChannel
            ?: return BlueBubblesSendOutcome.failed("no home channel")
        return send(home, content)
    }
}
