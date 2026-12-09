package com.hermes.agent.plugins.platforms.whatsapp

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.Socket

// Baileys bridge protocol client — asal `plugins/platforms/whatsapp/`
// (`adapter.py` + `bridge_ownership.py`) ke HTTP hissa ka Android roop.
//
// ASAL TRANSPORT: Node.js Baileys bridge (WhatsApp Web client) local
// HTTP API par chalta hai (`/health`, `/messages`, `/send`,
// `/send-media`, `/edit`, `/send-poll`, `/send-location`, `/typing`,
// `/read`, `/chat/<jid>`). Android par Node.js nahi chalta — bridge
// spawn karna (subprocess.Popen + `node bridge.js` + npm install +
// pidfile + lsof/ss kill) is port me NAHI hai aur kabhi nahi hoga.
// Yeh file sirf bridge *protocol* port karti hai: agar bridge kisi
// aur host (PC / server) par chal raha ho toh phone usse HTTP par
// baat kar sakta hai; standalone sender bhi yahi use karta hai.
//
// Bridge spawn/ownership (pidfile fingerprint, port scan kill,
// npm install) ke liye `WHATSAPP_BRIDGE_*` constants aur port
// resolution neeche hain — process management Android par nahi.

// Bridge se aaya health jawab — asal `/health` JSON.
data class WhatsAppBridgeHealth(
    val status: String,
    val session: String?,
    val scriptHash: String?,
    val sendReadReceipts: Boolean,
    val capabilities: Map<String, Boolean> = emptyMap()
)

/** Bridge call ka natija — asal `_post_bridge_message` ka roop. */
data class WhatsAppBridgeResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val raw: JsonObject? = null
)

/**
 * Bridge HTTP client. `baseUrl` jaise
 * `http://127.0.0.1:3000` (ya LAN host). Koi process spawn nahi
 * karta — sirf HTTP.
 */
class WhatsAppBridgeClient(
    private val baseUrl: String,
    private val http: OkHttpClient = defaultWhatsAppHttpClient()
) {
    private fun url(path: String): String = baseUrl.trimEnd('/') + "/" + path.trimStart('/')

    private suspend fun getJson(path: String, timeoutSeconds: Long = 10): JsonObject? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url(path)).get().build()
            try {
                http.newBuilder()
                    .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                    .newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@withContext null
                        val text = response.body?.string().orEmpty()
                        runCatching { WhatsAppJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
                    }
            } catch (_: Exception) {
                null
            }
        }

    /** `POST <path>` — JSON body, kamyab JSON ya typed galti. Bridge protocol primitive (standalone send bhi yahi use karta hai). */
    suspend fun postJson(path: String, payload: JsonObject, timeoutSeconds: Long = 30): WhatsAppBridgeResult =
        withContext(Dispatchers.IO) {
            val body = WhatsAppJson.encodeToString(JsonObject.serializer(), payload)
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder().url(url(path)).post(body).build()
            try {
                http.newBuilder()
                    .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
                    .writeTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                    .newCall(request).execute().use { response ->
                        val text = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            return@withContext WhatsAppBridgeResult(
                                success = false, error = text.ifEmpty { "HTTP ${response.code}" }
                            )
                        }
                        val data = runCatching {
                            WhatsAppJson.parseToJsonElement(text) as? JsonObject
                        }.getOrNull()
                        WhatsAppBridgeResult(
                            success = true,
                            messageId = data?.get("messageId")?.jsonPrimitive?.contentOrNull,
                            raw = data
                        )
                    }
            } catch (e: Exception) {
                WhatsAppBridgeResult(success = false, error = e.message ?: e.javaClass.simpleName)
            }
        }

    /**
     * Asal `_probe_bridge_health` — `GET /health` → health ya null.
     * Connection galti/timeout null deti hai (caller decide kare).
     */
    suspend fun probeHealth(): WhatsAppBridgeHealth? {
        val data = getJson("health", timeoutSeconds = 2) ?: return null
        return WhatsAppBridgeHealth(
            status = data["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            session = data["session"]?.jsonPrimitive?.contentOrNull,
            scriptHash = data["scriptHash"]?.jsonPrimitive?.contentOrNull,
            sendReadReceipts = data["sendReadReceipts"]?.jsonPrimitive?.contentOrNull
                ?.toBooleanStrictOrNull() ?: false,
            capabilities = (data["capabilities"] as? JsonObject)?.entries
                ?.mapNotNull { (k, v) ->
                    v.jsonPrimitive.contentOrNull?.toBooleanStrictOrNull()?.let { k to it }
                }?.toMap() ?: emptyMap()
        )
    }

    /** Asal `_poll_messages` ka ek poll — `GET /messages` (30s timeout). Bridge seedha JSON array deta hai. */
    suspend fun pollMessages(): List<WhatsAppBridgeMessage> {
        val text = withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url("messages")).get().build()
            try {
                http.newBuilder()
                    .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                    .newCall(request).execute().use { response ->
                        if (!response.isSuccessful) null else response.body?.string()
                    }
            } catch (_: Exception) {
                null
            }
        } ?: return emptyList()
        val arr = runCatching { WhatsAppJson.parseToJsonElement(text) as? JsonArray }.getOrNull()
            ?: return emptyList()
        return arr.mapNotNull { el ->
            runCatching { WhatsAppBridgeMessage.fromJson(el as JsonObject) }.getOrNull()
        }
    }

    /** Asal `send()` ka ek chunk — `POST /send`. */
    suspend fun postSend(chatId: String, message: String, replyTo: String? = null): WhatsAppBridgeResult {
        val payload = buildJsonObject {
            put("chatId", toWhatsappJid(chatId))
            put("message", message)
            if (replyTo != null) put("replyTo", replyTo)
        }
        return postJson("send", payload, timeoutSeconds = 30)
    }

    /** Asal `edit_message` — `POST /edit`. */
    suspend fun postEdit(chatId: String, messageId: String, content: String): WhatsAppBridgeResult {
        val payload = buildJsonObject {
            put("chatId", toWhatsappJid(chatId))
            put("messageId", messageId)
            put("message", content)
        }
        return postJson("edit", payload, timeoutSeconds = 15)
    }

    /** Asal `_send_media_to_bridge` — `POST /send-media`. */
    suspend fun postSendMedia(
        chatId: String,
        filePath: String,
        mediaType: String,
        caption: String? = null,
        fileName: String? = null
    ): WhatsAppBridgeResult {
        val file = File(filePath)
        if (!file.exists()) return WhatsAppBridgeResult(success = false, error = "File not found: $filePath")
        val payload = buildJsonObject {
            put("chatId", toWhatsappJid(chatId))
            put("filePath", filePath)
            put("mediaType", mediaType)
            if (caption != null) put("caption", caption)
            if (fileName != null) put("fileName", fileName)
        }
        return postJson("send-media", payload, timeoutSeconds = 120)
    }

    /** Asal `send_poll` — native WhatsApp poll (low-level primitive). */
    suspend fun postSendPoll(
        chatId: String,
        question: String,
        options: List<String>,
        selectableCount: Int = 1
    ): WhatsAppBridgeResult {
        val payload = buildJsonObject {
            put("chatId", toWhatsappJid(chatId))
            put("question", question)
            put("options", kotlinx.serialization.json.buildJsonArray {
                options.forEach { add(JsonPrimitive(it)) }
            })
            put("selectableCount", selectableCount)
        }
        return postJson("send-poll", payload, timeoutSeconds = 30)
    }

    /** Asal `send_location` — `POST /send-location`. */
    suspend fun postSendLocation(
        chatId: String,
        latitude: Double,
        longitude: Double,
        name: String? = null,
        address: String? = null
    ): WhatsAppBridgeResult {
        val payload = buildJsonObject {
            put("chatId", toWhatsappJid(chatId))
            put("latitude", latitude)
            put("longitude", longitude)
            if (name != null) put("name", name)
            if (address != null) put("address", address)
        }
        return postJson("send-location", payload, timeoutSeconds = 30)
    }

    /** Asal `send_typing` — `POST /typing` (best-effort). */
    suspend fun postTyping(chatId: String): Boolean {
        val payload = buildJsonObject { put("chatId", toWhatsappJid(chatId)) }
        return runCatching { postJson("typing", payload, timeoutSeconds = 5).success }.getOrDefault(false)
    }

    /** Asal `_send_read_receipt` — `POST /read` (key dict). */
    suspend fun postReadReceipt(key: JsonObject): Boolean {
        val payload = buildJsonObject { put("key", key) }
        return runCatching { postJson("read", payload, timeoutSeconds = 5).success }.getOrDefault(false)
    }

    /** Asal `get_chat_info` — `GET /chat/<jid>`. */
    suspend fun getChatInfo(chatId: String): Map<String, Any?> {
        val data = getJson("chat/${toWhatsappJid(chatId)}", timeoutSeconds = 10)
            ?: return mapOf("name" to chatId, "type" to "dm")
        return mapOf(
            "name" to (data["name"]?.jsonPrimitive?.contentOrNull ?: chatId),
            "type" to if (data["isGroup"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true) "group" else "dm",
            "participants" to ((data["participants"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList<String>())
        )
    }

    /**
     * Chunked text send — asal `send()`: markdown format karo,
     * code block bacha kar chunk karo, ek-ek chunk bhejo, chunk ke
     * beech 0.3s (rate limit se bacho). Reply-to sirf pehle chunk
     * par. `messageId` aakhri chunk ka.
     */
    suspend fun sendChunked(
        chatId: String,
        content: String,
        replyTo: String? = null,
        policy: WhatsAppPolicy = WhatsAppPolicy()
    ): WhatsAppBridgeResult {
        if (content.isBlank()) return WhatsAppBridgeResult(success = true)
        val chunks = com.hermes.agent.tools.truncateMessage(
            formatWhatsappMessage(content),
            policy.outgoingChunkLimit(),
            ::whatsappLen
        )
        val sentIds = mutableListOf<String>()
        var lastId: String? = null
        for ((idx, chunk) in chunks.withIndex()) {
            val result = postSend(chatId, chunk, replyTo = if (idx == 0) replyTo else null)
            if (!result.success) return WhatsAppBridgeResult(success = false, error = result.error)
            lastId = result.messageId
            if (lastId != null) sentIds.add(lastId)
            if (chunks.size > 1) delay(300)
        }
        return WhatsAppBridgeResult(success = true, messageId = lastId)
    }

    /**
     * Clarify poll — asal `send_clarify`: 2–12 choices ho toh native
     * poll (pick message text bankar aata hai); warna null (caller
     * text prompt bhejta hai).
     */
    suspend fun sendClarifyPoll(
        chatId: String,
        question: String,
        choices: List<String>?
    ): WhatsAppBridgeResult? {
        val clean = (choices ?: emptyList()).map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.size !in 2..12) return null
        val result = postSendPoll(chatId, question.trim(), clean, selectableCount = 1)
        if (!result.success) {
            Log.w("WhatsAppBridgeClient", "Native WhatsApp clarify poll failed; falling back to text: ${result.error}")
            return null
        }
        return result
    }
}

// -- Bridge port resolution (asal `bridge_ownership.py`) --------------------

/** Port free hai ya nahi — asal `port_is_free` (bind probe). */
fun whatsappBridgePortIsFree(port: Int): Boolean {
    return try {
        Socket().use { socket ->
            socket.bind(java.net.InetSocketAddress("127.0.0.1", port))
            true
        }
    } catch (_: Exception) {
        false
    }
}

/** Port record padho — asal `_read_port_record`. */
fun readWhatsappBridgePortRecord(record: File): Int {
    val text = record.readText(Charsets.UTF_8).trim()
    return text.toIntOrNull()
        ?: throw IllegalArgumentException("Bridge port record $record is not a port number; delete it to allocate a new port")
}

/**
 * Launch profile ka bridge port — asal `standalone_bridge_port`:
 * explicit config jeetta hai, phir profile ka persisted record
 * (secondary bankar likha tha), phir historical default 3000.
 * Kabhi allocate nahi karta.
 */
fun standaloneWhatsappBridgePort(home: File, explicit: Int?): Int {
    val port = if (explicit != null) {
        explicit
    } else {
        val record = File(home, "platforms/whatsapp/bridge_port")
        if (!record.exists()) return WHATSAPP_BRIDGE_DEFAULT_PORT
        readWhatsappBridgePortRecord(record)
    }
    require(port in 1..65535) { "Invalid bridge port $port" }
    return port
}

/**
 * Secondary profile ka bridge port — asal `secondary_bridge_port`:
 * explicit > record > 3001..3999 me pehla free (sibling claims
 * ko chhod kar; bind probe akela kaafi nahi — band bridge wala
 * sibling bhi apna port claim karta hai).
 */
fun secondaryWhatsappBridgePort(home: File, explicit: Int?): Int {
    val record = File(home, "platforms/whatsapp/bridge_port")
    if (explicit != null) {
        val port = explicit
        require(port in 1..65535) { "Invalid bridge port $port" }
        return port
    }
    if (record.exists()) {
        val port = readWhatsappBridgePortRecord(record)
        require(port in 1..65535) { "Invalid bridge port $port" }
        return port
    }
    val claimed = mutableSetOf<Int>()
    val profilesDir = home.parentFile
    if (profilesDir != null) {
        for (siblingRecord in profilesDir.listFiles().orEmpty()) {
            val candidate = File(siblingRecord, "platforms/whatsapp/bridge_port")
            if (candidate.exists() && candidate != record) {
                runCatching { claimed.add(readWhatsappBridgePortRecord(candidate)) }
            }
        }
    }
    for (port in WHATSAPP_BRIDGE_SECONDARY_PORT_FIRST..WHATSAPP_BRIDGE_SECONDARY_PORT_LAST) {
        if (port !in claimed && whatsappBridgePortIsFree(port)) {
            record.parentFile?.mkdirs()
            record.writeText(port.toString(), Charsets.UTF_8)
            return port
        }
    }
    throw IllegalStateException(
        "No free bridge port in $WHATSAPP_BRIDGE_SECONDARY_PORT_FIRST..$WHATSAPP_BRIDGE_SECONDARY_PORT_LAST"
    )
}

// -- Bridge message → event (asal `_build_message_event` ka pure hissa) ----

/** Owner-typed inbound text prefix — asal `_OWNER_REPLY_PREFIX`. */
const val WHATSAPP_OWNER_REPLY_PREFIX = "[owner reply] "

/**
 * Bridge path guard — asal `_is_allowed_bridge_path`: absolute
 * path cache dir ke andar hi hona chahiye (rogue bridge `/etc/passwd`
 * na de sake). Symlink resolve karke check karo.
 */
fun isAllowedWhatsappBridgePath(path: String, cacheDirs: List<File>): Boolean {
    return try {
        val resolved = File(path).canonicalFile
        cacheDirs.any { dir ->
            runCatching {
                resolved.path.startsWith(dir.canonicalFile.path + File.separator) ||
                    resolved == dir.canonicalFile
            }.getOrDefault(false)
        }
    } catch (_: Exception) {
        false
    }
}

/**
 * Bridge message → inbound event (pure mapping; media download
 * caller karta hai — `resolveMedia` remote URL ko local path me
 * badalta hai, null = media chhodo). Quoted media bhi yahi jodta
 * hai (bridge cache guard ke saath).
 */
fun buildBridgeInboundEvent(
    message: WhatsAppBridgeMessage,
    policy: WhatsAppPolicy,
    cacheDirs: List<File> = emptyList(),
    resolveMedia: (url: String, type: WhatsAppInboundType) -> String? = { url, _ -> url },
    quotedMediaLookup: (chatId: String, replyId: String) -> List<Pair<String, String>> = { _, _ -> emptyList() }
): WhatsAppInboundEvent? {
    if (!policy.shouldProcessMessage(message.toGateInput())) return null
    val msgType = message.classifyType()
    var body = message.body
    if (message.isGroup) {
        body = message.toGateInput().cleanBotMentionText(body)
    }
    // Captionless voice note ka bridge placeholder — audio hi payload hai.
    if (msgType == WhatsAppInboundType.VOICE && body.trim().lowercase() == "[ptt received]") {
        body = ""
    }
    val cachedUrls = mutableListOf<String>()
    val mediaTypes = mutableListOf<String>()
    for (url in message.mediaUrls) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            if (msgType in setOf(
                    WhatsAppInboundType.PHOTO, WhatsAppInboundType.VOICE, WhatsAppInboundType.AUDIO
                )
            ) {
                val local = resolveMedia(url, msgType) ?: continue
                cachedUrls.add(local)
                mediaTypes.add(message.mime.ifEmpty { "application/octet-stream" })
            } else {
                cachedUrls.add(url)
                mediaTypes.add(message.mime.ifEmpty { "application/octet-stream" })
            }
        } else if (File(url).isAbsolute) {
            if (!isAllowedWhatsappBridgePath(url, cacheDirs)) {
                Log.w("WhatsAppBridgeClient", "Rejected bridge media path outside cache dir: $url")
                continue
            }
            cachedUrls.add(url)
            mediaTypes.add(message.mime.ifEmpty { "application/octet-stream" })
        } else {
            cachedUrls.add(url)
            mediaTypes.add("unknown")
        }
    }
    // Quoted media — bridge cache guard; na mile toh sent index se.
    if (message.hasQuotedMessage) {
        for (path in message.quotedMediaUrls) {
            if (File(path).isAbsolute && isAllowedWhatsappBridgePath(path, cacheDirs)) {
                cachedUrls.add(path)
                mediaTypes.add(
                    WHATSAPP_BRIDGE_QUOTED_MIME[message.quotedMediaType.orEmpty()]
                        ?: "application/octet-stream"
                )
            }
        }
        if (cachedUrls.size == message.mediaUrls.size && message.quotedMessageId != null) {
            for ((path, mime) in quotedMediaLookup(message.chatId, message.quotedMessageId)) {
                cachedUrls.add(path)
                mediaTypes.add(mime)
            }
        }
    }
    var mediaTextInlined: List<Boolean> = emptyList()
    if (msgType == WhatsAppInboundType.DOCUMENT && cachedUrls.isNotEmpty()) {
        val injected = injectWhatsappDocumentText(cachedUrls, body)
        body = injected.first
        mediaTextInlined = injected.second
    }
    val metadata = mutableMapOf<String, String>()
    if (message.nativeType.isNotBlank()) metadata["whatsapp_native_type"] = message.nativeType
    if (message.fromOwner) {
        metadata["whatsapp_from_owner"] = "true"
        if (!body.startsWith(WHATSAPP_OWNER_REPLY_PREFIX)) {
            body = WHATSAPP_OWNER_REPLY_PREFIX + body
        }
    }
    return WhatsAppInboundEvent(
        text = body,
        type = msgType,
        source = WhatsAppSource(
            chatId = message.chatId,
            chatName = message.chatName,
            chatType = if (message.isGroup) "group" else "dm",
            userId = message.senderId,
            userName = message.senderName,
            messageId = message.messageId.orEmpty(),
            fromOwner = message.fromOwner
        ),
        messageId = message.messageId,
        mediaPaths = cachedUrls,
        mediaTypes = mediaTypes,
        mediaTextInlined = mediaTextInlined,
        replyToMessageId = message.quotedMessageId,
        replyToText = message.quotedText?.trim()?.ifEmpty { null },
        replyToAuthorId = normalizeWhatsappId(message.quotedParticipant).ifEmpty { null },
        replyToIsOwnMessage = message.toGateInput().isReplyToBot(),
        metadata = metadata,
        rawMessage = message.raw
    )
}

/**
 * Document text inject — asal `_inject_document_text` (bridge wala):
 * ≤100KB text-readable file ka content body ke aage jodo; file naam
 * se `doc_<hex>_` prefix hata kar dikhao.
 */
fun injectWhatsappDocumentText(cachedUrls: List<String>, body: String): Pair<String, List<Boolean>> {
    val inlined = MutableList(cachedUrls.size) { false }
    var newBody = body
    for ((i, docPath) in cachedUrls.withIndex()) {
        val file = File(docPath)
        val ext = ".${file.extension.lowercase()}"
        if (ext !in WHATSAPP_TEXT_INJECT_EXTS) continue
        try {
            val size = file.length()
            if (size > WHATSAPP_MAX_TEXT_INJECT_BYTES) {
                Log.i("WhatsAppBridgeClient", "Skipping text injection for $docPath ($size bytes > $WHATSAPP_MAX_TEXT_INJECT_BYTES)")
                continue
            }
            val content = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val parts = file.name.split("_", limit = 3)
            val displayName = if (parts.size >= 3) parts[2] else file.name
            val injection = "[Content of $displayName]:\n$content"
            newBody = if (newBody.isEmpty()) injection else "$injection\n\n$newBody"
            inlined[i] = true
        } catch (e: Exception) {
            Log.e("WhatsAppBridgeClient", "Failed to read document text: ${e.message}")
        }
    }
    return newBody to inlined
}

// -- Standalone send (asal `_standalone_send`, cron/gateway ke bahar) --------

/**
 * Standalone send — asal `_standalone_send`: gateway ke bahar se
 * (cron) bridge par bhejo. Pehle `/health` se session check (doosre
 * profile ka bridge ho toh kuch mat bhejo); mentions sirf pehle
 * payload par; caption sirf ek media file par.
 *
 * @param media (local path, isVoice) list.
 */
suspend fun WhatsAppBridgeClient.standaloneSend(
    ownSessionPath: String,
    chatId: String,
    message: String?,
    mediaFiles: List<Pair<String, Boolean>> = emptyList(),
    forceDocument: Boolean = false,
    caption: String? = null,
    mentions: List<String>? = null
): Map<String, Any?> {
    val health = probeHealth()
        ?: return mapOf("error" to "WhatsApp bridge is not running")
    val reportedSession = health.session
    if (!reportedSession.isNullOrEmpty() && reportedSession != ownSessionPath) {
        return mapOf(
            "error" to "WhatsApp bridge serves another profile's session ($reportedSession); " +
                "nothing was sent. Give each profile its own platforms.whatsapp.extra.bridge_port."
        )
    }
    val normalizedChatId = toWhatsappJid(chatId)
    var pendingMentions = normalizeOutboundMentions(mentions)
    if (pendingMentions.isNotEmpty() && health.capabilities["outboundMentions"] != true) {
        return mapOf(
            "error" to "WhatsApp bridge does not support native mentions; restart it from the same Hermes version."
        )
    }
    val mediaCaption = if (!caption.isNullOrEmpty() && mediaFiles.size == 1) caption else null
    var lastMessageId: String? = null
    fun withMentions(payload: JsonObject): JsonObject {
        if (pendingMentions.isEmpty()) return payload
        val withMentions = buildJsonObject {
            payload.entries.forEach { (k, v) -> put(k, v) }
            put("mentions", kotlinx.serialization.json.buildJsonArray {
                pendingMentions.forEach { add(JsonPrimitive(it)) }
            })
        }
        pendingMentions = emptyList()
        return withMentions
    }
    // 1) Text pehle (media-only ho ya caption par text ho toh skip).
    if (!message.isNullOrBlank() && mediaCaption == null) {
        val payload = withMentions(buildJsonObject {
            put("chatId", normalizedChatId)
            put("message", message)
        })
        val result = postJson("send", payload, timeoutSeconds = 30)
        if (!result.success) return mapOf("error" to "WhatsApp bridge error: ${result.error}")
        lastMessageId = result.messageId ?: lastMessageId
    }
    // 2) Har media file native attachment ki tarah.
    for ((mediaPath, isVoice) in mediaFiles) {
        val file = File(mediaPath)
        if (!file.exists()) {
            if (mediaCaption != null) {
                runCatching {
                    val payload = withMentions(buildJsonObject {
                        put("chatId", normalizedChatId)
                        put("message", mediaCaption)
                    })
                    postJson("send", payload, timeoutSeconds = 30)
                }.onFailure {
                    Log.w("WhatsAppBridgeClient", "WhatsApp caption-fallback send failed for missing media")
                }
            }
            return mapOf("error" to "WhatsApp media file not found: $mediaPath")
        }
        val mediaType = bridgeMediaTypeForFile(mediaPath, isVoice, forceDocument)
        val payload = withMentions(buildJsonObject {
            put("chatId", normalizedChatId)
            put("filePath", mediaPath)
            put("mediaType", mediaType)
            if (mediaType == "document") put("fileName", file.name)
            if (mediaCaption != null) put("caption", mediaCaption)
        })
        val result = postJson("send-media", payload, timeoutSeconds = 120)
        if (!result.success) return mapOf("error" to "WhatsApp media error: ${result.error}")
        lastMessageId = result.messageId ?: lastMessageId
    }
    return mapOf(
        "success" to true,
        "platform" to "whatsapp",
        "chat_id" to normalizedChatId,
        "message_id" to lastMessageId
    )
}
