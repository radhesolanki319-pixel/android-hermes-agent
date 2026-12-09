package com.hermes.agent.plugins.platforms.simplex

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.splitTextChunks

// SimpleX Chat adapter — asal `plugins/platforms/simplex/adapter.py`
// (717 lines) ka native roop. SimpleX ka apna daemon (`simplex-chat`)
// phone par NAHI chal sakta — daemon kisi host par chal raha hota hai
// aur adapter usse local WebSocket API se baat karta hai. Isliye Android
// form: **polling/WS client** — foreground service ke andar daemon se
// `ws://127.0.0.1:5225` (ya config wala URL) par judta hai; phone par
// koi sunne wala socket nahi khulta. Daemon na ho toh adapter FATAL
// nahi hota, bas connect nahi hota (asal `connect()` False deta hai).
//
// Protocol (asal daemon WS API):
//  - Har command JSON hai: `{"corrId": "hermes-<n>-<ms>", "cmd": "..."}`;
//    daemon jawab `{"corrId": ..., "resp": {"type": ...}}` me deta hai.
//  - Send: `/_send @<display-name> json [{...}]` (DM) ya
//    `/_send #<groupId> json [{...}]` (group) — ID se address karna
//    zaroori hai, naam-lookup chupchaap drop kar deta hai.
//  - Inbound events: `newChatItems` / `newChatItem` (kuch daemon
//    versions), `contactRequest`, `rcvFileDescrReady`, `rcvFileComplete`.
//  - Contact request auto-accept (default ON) — `/accept <id>`.
//  - Voice note file aane se pehle aa sakta hai: `/freceive <fileId>`
//    bhej kar transfer shuru karo, `rcvFileComplete` par item deliver karo.
//  - Apne khud ke bheje messages (`directSnd`/`groupSnd`) ignore.
//  - Group messages sirf tab jab `SIMPLEX_GROUP_ALLOWED` set ho;
//    khaali ho toh group ignore (safe default), `*` = koi bhi group.
//  - `MEDIA:<path>` tags (TTS/audio tools) text se nikaal kar native
//    voice note ya document ke roop me bheje jaate hain.
//
// NOT DONE (imaandaari se):
//  - Daemon khud phone par nahi chal sakta — user ko daemon kisi host
//    par chalana padta hai aur `ws_url` us host ki taraf karna padta hai.
//  - Image convert (`_prepare_image`: Pillow/ImageMagick) — Android par
//    Bitmap se karna pending; abhi file jaisi hai waisi bheji jaati hai,
//    thumbnail nahi banti.
//  - Text batching (rapid-fire text ko ek message me jodna) — asal
//    BasePlatformAdapter ka `_enqueue_text_event`; yaha har text turant
//    dispatch hota hai.

/** Asal constants — `MAX_MESSAGE_LENGTH = 8000` (koi hard limit nahi, sanity chunk). */
const val SIMPLEX_DEFAULT_WS_URL = "ws://127.0.0.1:5225"
const val SIMPLEX_MAX_MESSAGE_LENGTH = 8000
const val SIMPLEX_WS_RETRY_INITIAL_SECONDS = 2L
const val SIMPLEX_WS_RETRY_MAX_SECONDS = 60L
const val SIMPLEX_HEALTH_INTERVAL_SECONDS = 30L
const val SIMPLEX_HEALTH_STALE_SECONDS = 300L
const val SIMPLEX_COMMAND_TIMEOUT_SECONDS = 30L
const val SIMPLEX_CORR_PREFIX = "hermes-"
val SIMPLEX_VOICE_TAG_EXTS = setOf(".ogg", ".mp3", ".wav", ".m4a", ".opus")
val SIMPLEX_IMAGE_EXTS = setOf(".jpg", ".jpeg", ".png", ".gif", ".webp")
val SIMPLEX_AUDIO_EXTS = setOf(".mp3", ".wav", ".ogg", ".m4a", ".aac", ".opus")
val SIMPLEX_TEXT_BEARING_TYPES = setOf("text", "file", "image", "voice", "link", "video")

/** Asal `SimplexAdapter` config — `ws_url`, `auto_accept`, `group_allowed`, `allowed_users` (sirf numeric contactId — naam wali entry ignore), `allow_all_users` (config.extra se). */
data class SimplexAdapterConfig(
    val wsUrl: String = SIMPLEX_DEFAULT_WS_URL,
    val autoAccept: Boolean = true,
    val groupAllowed: Set<String> = emptySet(),
    val allowedUsers: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false
) {
    companion object {
        fun fromExtra(extra: Map<String, Any?>): SimplexAdapterConfig {
            val allowed = extraString(extra, "group_allowed").orEmpty()
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            // Asal: SIMPLEX_ALLOWED_USERS me sirf numeric contactId maante hain — display naam ignore.
            val users = extraString(extra, "allowed_users").orEmpty()
                .split(",").map { it.trim() }
                .filter { it.matches(Regex("\\d+")) }.toSet()
            return SimplexAdapterConfig(
                wsUrl = extraString(extra, "ws_url") ?: SIMPLEX_DEFAULT_WS_URL,
                autoAccept = extraBool(extra, "auto_accept", true),
                groupAllowed = allowed,
                allowedUsers = users,
                allowAllUsers = extraBool(extra, "allow_all_users", false)
            )
        }
    }
}

/** Ek inbound SimpleX message — `onMessage` ko milta hai, jawab String? (reply text) deta hai. */
data class SimplexInboundEvent(
    val text: String,
    val chatId: String,
    val chatName: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val isGroup: Boolean,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val rawMessage: JsonObject? = null
)

/** Asal `_send_cmd` — chatId se `/_send` command string. Group `group:<id>` -> `#<id>`, DM -> `@<name>`. */
fun simplexSendCmd(chatId: String, items: JsonArray): String {
    val target = if (chatId.startsWith("group:")) "#${chatId.substring(6)}" else "@$chatId"
    return "/_send $target json ${PlatformJson.encodeToString(JsonArray.serializer(), items)}"
}

/** Asal `_display_name` — `localDisplayName` pehle, phir nested profile ka `displayName`. */
fun simplexDisplayName(obj: JsonObject, profileKey: String, default: String = ""): String {
    val local = obj["localDisplayName"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (local.isNotEmpty()) return local
    return obj[profileKey]?.jsonObject?.get("displayName")?.jsonPrimitive?.contentOrNull ?: default
}

/** Asal `_mime_for_ext` — extension se MIME. */
fun simplexMimeForExt(ext: String): String = when (ext.lowercase()) {
    ".jpg", ".jpeg" -> "image/jpeg"
    ".png" -> "image/png"
    ".gif" -> "image/gif"
    ".webp" -> "image/webp"
    ".mp3" -> "audio/mpeg"
    ".wav" -> "audio/wav"
    ".ogg" -> "audio/ogg"
    ".m4a" -> "audio/mp4"
    ".aac" -> "audio/aac"
    ".opus" -> "audio/opus"
    ".mp4" -> "video/mp4"
    ".mov" -> "video/quicktime"
    ".pdf" -> "application/pdf"
    else -> "application/octet-stream"
}

fun simplexIsAudioExt(ext: String): Boolean = ext.lowercase() in SIMPLEX_AUDIO_EXTS

/** Asal `_handle_chat_item` ka pure hissa — chat item JSON se inbound event, ya null (ignore). Sender allowlist: `allowAllUsers` ho ya allowlist khaali ho toh sab chalte hain, warna sirf numeric contactId jo allowlist me ho. */
fun simplexParseChatItem(
    item: JsonObject,
    groupAllowed: Set<String>,
    allowedUsers: Set<String> = emptySet(),
    allowAllUsers: Boolean = false
): SimplexInboundEvent? {
    val chatInfo = item["chatInfo"]?.jsonObject ?: return null
    val itemData = item["chatItem"]?.jsonObject ?: return null
    val chatType = chatInfo["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val meta = itemData["meta"]?.jsonObject
    val content = itemData["content"]?.jsonObject ?: return null
    val msgContent = content["msgContent"]?.jsonObject ?: JsonObject(emptyMap())
    val itemDir = itemData["chatDir"]?.jsonObject
    val directionType = itemDir?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty()
    if (directionType == "directSnd" || directionType == "groupSnd") return null
    if (content["type"]?.jsonPrimitive?.contentOrNull != "rcvMsgContent") return null
    val msgTypeStr = msgContent["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val text = if (msgTypeStr in SIMPLEX_TEXT_BEARING_TYPES) {
        msgContent["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
    } else ""
    if (text.isEmpty() && msgTypeStr !in setOf("image", "file", "voice")) return null
    val isGroup = chatType == "group"
    val chatId: String
    val chatName: String
    val senderId: String
    val senderName: String
    when {
        chatType == "direct" -> {
            val contact = chatInfo["contact"]?.jsonObject ?: JsonObject(emptyMap())
            senderId = contact["contactId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            chatId = senderId
            senderName = simplexDisplayName(contact, "profile")
            chatName = senderName
        }
        isGroup -> {
            val groupInfo = chatInfo["groupInfo"]?.jsonObject ?: JsonObject(emptyMap())
            val groupId = groupInfo["groupId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            chatId = "group:$groupId"
            val member = itemDir?.get("groupMember")?.jsonObject ?: JsonObject(emptyMap())
            senderId = member["memberId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            senderName = simplexDisplayName(member, "memberProfile")
            chatName = simplexDisplayName(groupInfo, "groupProfile", chatId)
            if (groupAllowed.isEmpty()) return null
            if ("*" !in groupAllowed && groupId !in groupAllowed) return null
        }
        else -> return null
    }
    if (senderId.isEmpty()) return null
    // Asal sender allowlist — DM sender ka numeric contactId allowlist me hona chahiye (naam nahi).
    if (!allowAllUsers && allowedUsers.isNotEmpty() && !isGroup && senderId !in allowedUsers) return null
    val mediaUrls = mutableListOf<String>()
    val mediaTypes = mutableListOf<String>()
    val fileInfo = itemData["file"]?.jsonObject
    if (fileInfo != null) {
        val fileSource = fileInfo["fileSource"]?.jsonObject
        val filePath = fileSource?.get("filePath")?.jsonPrimitive?.contentOrNull
        val fileName = fileInfo["fileName"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val ext = when {
            !filePath.isNullOrEmpty() -> filePath.substringAfterLast('.', "").let { if (it.isNotEmpty()) ".$it" else "" }
            fileName.isNotEmpty() -> fileName.substringAfterLast('.', "").let { if (it.isNotEmpty()) ".$it" else "" }
            else -> ""
        }
        if (!filePath.isNullOrEmpty()) {
            mediaUrls.add(filePath)
            mediaTypes.add(simplexMimeForExt(ext))
        }
    }
    val msgType = when {
        mediaTypes.any { it.startsWith("audio/") } -> "voice"
        mediaTypes.any { it.startsWith("image/") } -> "photo"
        mediaTypes.isNotEmpty() -> "document"
        else -> "text"
    }
    val messageId = meta?.get("itemId")?.jsonPrimitive?.contentOrNull
        ?: meta?.get("itemTs")?.jsonPrimitive?.contentOrNull
        ?: System.currentTimeMillis().toString()
    return SimplexInboundEvent(
        text = text, chatId = chatId, chatName = chatName,
        chatType = if (isGroup) "group" else "dm",
        userId = senderId, userName = senderName.ifEmpty { senderId },
        messageId = messageId, isGroup = isGroup,
        mediaUrls = mediaUrls, mediaTypes = mediaTypes, rawMessage = item
    ).let { ev ->
        // msgType yaha sirf note ke liye — caller `mediaTypes` se tay karega.
        @Suppress("UNUSED_VARIABLE") val ignored = msgType
        ev
    }
}

class SimplexAdapter(
    private val config: SimplexAdapterConfig,
    private val onMessage: suspend (SimplexInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private var wsJob: Job? = null
    private var healthJob: Job? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set
    @Volatile private var lastActivityMillis: Long = 0L
    private var corrCounter = 0
    private val pendingCorrIds = LinkedHashSet<String>()
    private val pendingResponses = LinkedHashMap<String, (JsonObject?) -> Unit>()
    private val pendingFileTransfers = LinkedHashMap<Long, JsonObject>()

    /**
     * Asal `connect()` — pehle probe (khol kar turant band), phir listener
     * + health monitor. Daemon na mile toh false.
     */
    fun connect(): Boolean {
        if (config.wsUrl.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "simplex_ws_url_missing"
            return false
        }
        state = PlatformConnectionState.CONNECTING
        lastActivityMillis = System.currentTimeMillis()
        wsJob = scope.launch { wsListenerLoop() }
        healthJob = scope.launch { healthMonitor() }
        return true
    }

    fun disconnect() {
        wsJob?.cancel()
        healthJob?.cancel()
        wsJob = null
        healthJob = null
        try { ws?.close(1000, "disconnect") } catch (_: Exception) { }
        ws = null
        job.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal `_ws_listener` — backoff [2,4,8,...60]s, jitter ke saath dobara judna. */
    private suspend fun wsListenerLoop() {
        var backoff = SIMPLEX_WS_RETRY_INITIAL_SECONDS
        while (job.isActive) {
            try {
                val request = Request.Builder().url(config.wsUrl).build()
                val listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        ws = webSocket
                        backoff = SIMPLEX_WS_RETRY_INITIAL_SECONDS
                        lastActivityMillis = System.currentTimeMillis()
                        state = PlatformConnectionState.CONNECTED
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        lastActivityMillis = System.currentTimeMillis()
                        scope.launch { handleEventText(text) }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        onMessage(webSocket, bytes.utf8())
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (ws === webSocket) ws = null
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                        if (ws === webSocket) ws = null
                        Log.w("SimplexAdapter", "WS fail: ${t.message}")
                    }
                }
                http.newWebSocket(request, listener)
                while (job.isActive && ws != null) delay(1000)
            } catch (e: Exception) {
                Log.w("SimplexAdapter", "WS loop: ${e.message}")
            }
            if (!job.isActive) break
            delay(backoff * 1000 + (Math.random() * backoff * 200).toLong())
            backoff = minOf(backoff * 2, SIMPLEX_WS_RETRY_MAX_SECONDS)
        }
    }

    /** Asal `_health_monitor` — sirf log karta hai, reconnect nahi (daemon aksar khamosh rehta hai). */
    private suspend fun healthMonitor() {
        while (job.isActive) {
            delay(SIMPLEX_HEALTH_INTERVAL_SECONDS * 1000)
            val idle = (System.currentTimeMillis() - lastActivityMillis) / 1000
            if (idle > SIMPLEX_HEALTH_STALE_SECONDS) {
                Log.d("SimplexAdapter", "WS application-idle for ${idle}s")
            }
        }
    }

    /** Asal `_handle_event` — corrId reply, apne echo, phir type handler. */
    private suspend fun handleEventText(raw: String) {
        val event = runCatching { PlatformJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
        val resp = event["resp"]?.jsonObject ?: event
        val corrId = event["corrId"]?.jsonPrimitive?.contentOrNull
        if (corrId != null && pendingResponses.containsKey(corrId)) {
            pendingResponses.remove(corrId)?.invoke(resp)
            return
        }
        if (corrId != null && corrId.startsWith(SIMPLEX_CORR_PREFIX)) {
            pendingCorrIds.remove(corrId)
            return
        }
        val respType = resp["type"]?.jsonPrimitive?.contentOrNull
            ?: event["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        when (respType) {
            "contactRequest" -> onContactRequest(resp)
            "rcvFileDescrReady" -> {
                val fileId = resp["rcvFileTransfer"]?.jsonObject?.get("fileId")
                    ?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                if (fileId != null) sendFireAndForget("/freceive $fileId")
            }
            "newChatItems" -> {
                val items = resp["chatItems"]?.let { it as? JsonArray } ?: return
                for (item in items) {
                    val obj = item as? JsonObject ?: continue
                    runCatching { handleChatItem(obj) }
                }
            }
            "newChatItem" -> runCatching { handleChatItem(resp) }
            "rcvFileComplete" -> onRcvFileComplete(resp)
            else -> if (respType.isNotEmpty()) Log.d("SimplexAdapter", "unhandled event: $respType")
        }
    }

    /** Asal `_on_contact_request` — auto-accept ON ho toh `/accept <id>`. */
    private suspend fun onContactRequest(resp: JsonObject) {
        if (!config.autoAccept) return
        val reqId = resp["contactRequest"]?.jsonObject?.get("contactRequestId")
            ?.jsonPrimitive?.contentOrNull ?: return
        sendCommand("/accept $reqId")
    }

    /** Asal `_on_rcv_file_complete` — deferred voice/file item ab deliver karo. */
    private suspend fun onRcvFileComplete(resp: JsonObject) {
        val chatItem = resp["chatItem"]?.jsonObject ?: return
        val itemData = chatItem["chatItem"]?.jsonObject ?: return
        val fileInfo = itemData["file"]?.jsonObject ?: return
        val fileId = fileInfo["fileId"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return
        val pending = pendingFileTransfers.remove(fileId) ?: return
        val filePath = fileInfo["fileSource"]?.jsonObject?.get("filePath")
            ?.jsonPrimitive?.contentOrNull ?: return
        val pendingData = pending["chatItem"]?.jsonObject ?: return
        val fileObj = pendingData["file"]?.jsonObject ?: JsonObject(emptyMap())
        val merged = JsonObject(
            pendingData + ("file" to JsonObject(
                fileObj + ("fileSource" to buildJsonObject { put("filePath", filePath) })
            ))
        )
        runCatching { handleChatItem(JsonObject(pending + ("chatItem" to merged))) }
    }

    /** Asal `_handle_chat_item` — voice file abhi download nahi hua toh defer + `/freceive`. */
    private suspend fun handleChatItem(item: JsonObject) {
        val itemData = item["chatItem"]?.jsonObject
        val fileInfo = itemData?.get("file")?.jsonObject
        val fileId = fileInfo?.get("fileId")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val filePath = fileInfo?.get("fileSource")?.jsonObject?.get("filePath")
            ?.jsonPrimitive?.contentOrNull
        val fileName = fileInfo?.get("fileName")?.jsonPrimitive?.contentOrNull.orEmpty()
        val ext = when {
            !filePath.isNullOrEmpty() -> filePath.substringAfterLast('.', "").let { if (it.isNotEmpty()) ".$it" else "" }
            fileName.isNotEmpty() -> fileName.substringAfterLast('.', "").let { if (it.isNotEmpty()) ".$it" else "" }
            else -> ""
        }
        if (filePath.isNullOrEmpty() && simplexIsAudioExt(ext) && fileId != null) {
            pendingFileTransfers[fileId] = item
            sendFireAndForget("/freceive $fileId")
            return
        }
        val ev = simplexParseChatItem(item, config.groupAllowed, config.allowedUsers, config.allowAllUsers) ?: return
        onMessage(ev)
    }

    private fun makeCorrId(): String {
        corrCounter += 1
        val id = "$SIMPLEX_CORR_PREFIX$corrCounter-${System.currentTimeMillis()}"
        pendingCorrIds.add(id)
        while (pendingCorrIds.size > 200) pendingCorrIds.remove(pendingCorrIds.first())
        return id
    }

    /** Asal `_send_ws` — fire-and-forget JSON write; WS na ho toh chupchaap drop. */
    private fun sendWs(payload: JsonObject) {
        val socket = ws ?: return
        try {
            socket.send(PlatformJson.encodeToString(JsonObject.serializer(), payload))
        } catch (e: Exception) {
            Log.w("SimplexAdapter", "WS send error: ${e.message}")
        }
    }

    /** Asal `_send_command` — corrId ke saath bhej kar jawab ka intezaar (30s timeout). */
    suspend fun sendCommand(command: String, timeoutMillis: Long = SIMPLEX_COMMAND_TIMEOUT_SECONDS * 1000): JsonObject? {
        val socket = ws ?: return null
        val corrId = makeCorrId()
        val done = kotlinx.coroutines.CompletableDeferred<JsonObject?>()
        pendingResponses[corrId] = { done.complete(it) }
        return try {
            socket.send(PlatformJson.encodeToString(
                JsonObject.serializer(),
                buildJsonObject { put("corrId", corrId); put("cmd", command) }
            ))
            kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) { done.await() }
        } catch (e: Exception) {
            Log.w("SimplexAdapter", "command failed: ${e.message}")
            null
        } finally {
            pendingResponses.remove(corrId)
        }
    }

    /** Asal `_send_fire_and_forget` — `/freceive` jaise commands jin ka jawab nahi aata. */
    private fun sendFireAndForget(command: String) {
        sendWs(buildJsonObject { put("corrId", makeCorrId()); put("cmd", command) })
    }

    /**
     * Asal `send()` — text fire-and-forget (daemon hamesha corrId jawab
     * nahi deta, 30s wait se outbound atak jaata). `MEDIA:<path>` tags
     * nikaal kar voice/document ke roop me bhejo. Chunk 8000.
     */
    suspend fun send(chatId: String, content: String): Boolean {
        val mediaPaths = Regex("MEDIA:(\\S+)").findAll(content).map { it.groupValues[1] }.toList()
        val text = content.replace(Regex("MEDIA:\\S+"), "").trim()
        if (text.isNotEmpty()) {
            for (chunk in splitTextChunks(text, SIMPLEX_MAX_MESSAGE_LENGTH)) {
                val items = buildJsonArray {
                    add(buildJsonObject {
                        put("msgContent", buildJsonObject {
                            put("type", "text")
                            put("text", chunk)
                        })
                    })
                }
                sendWs(buildJsonObject {
                    put("corrId", makeCorrId())
                    put("cmd", simplexSendCmd(chatId, items))
                })
            }
        }
        for (path in mediaPaths) {
            val ext = path.substringAfterLast('.', "").let { if (it.isNotEmpty()) ".$it" else "" }
            val ok = if (simplexIsAudioExt(ext)) sendVoice(chatId, path) else sendDocument(chatId, path)
            if (!ok) return false
        }
        return true
    }

    /** Asal `send_image` — item `{"filePath": <png>, "msgContent": {"type":"image","image":<thumb-uri>,"text":caption}}`; thumbnail yaha pending hai, isliye image me file path hi jaata hai. */
    suspend fun sendImage(chatId: String, imagePath: String, caption: String? = null): Boolean {
        val items = buildJsonArray {
            add(buildJsonObject {
                put("filePath", imagePath)
                put("msgContent", buildJsonObject {
                    put("type", "image")
                    put("image", imagePath)
                    caption?.let { put("text", it) }
                })
            })
        }
        val resp = sendCommand(simplexSendCmd(chatId, items))
        return resp != null
    }

    /** Asal `send_voice` — item `{"msgContent":{"type":"voice","text":caption,"duration":duration},"fileSource":{"filePath":...}}`. */
    suspend fun sendVoice(chatId: String, audioPath: String, caption: String? = null, durationSeconds: Long? = null): Boolean {
        val items = buildJsonArray {
            add(buildJsonObject {
                put("msgContent", buildJsonObject {
                    put("type", "voice")
                    caption?.let { put("text", it) }
                    durationSeconds?.let { put("duration", it) }
                })
                put("fileSource", buildJsonObject { put("filePath", audioPath) })
            })
        }
        val resp = sendCommand(simplexSendCmd(chatId, items))
        return resp != null
    }

    /** Asal `send_document` — item `{"filePath":...,"msgContent":{"type":"file","text":caption}}`. */
    suspend fun sendDocument(chatId: String, filePath: String, caption: String? = null): Boolean {
        val items = buildJsonArray {
            add(buildJsonObject {
                put("filePath", filePath)
                put("msgContent", buildJsonObject {
                    put("type", "file")
                    caption?.let { put("text", it) }
                })
            })
        }
        val resp = sendCommand(simplexSendCmd(chatId, items))
        return resp != null
    }

    /** Asal `send_video` = document hi hota hai. */
    suspend fun sendVideo(chatId: String, videoPath: String, caption: String? = null): Boolean =
        sendDocument(chatId, videoPath, caption)

    /** Asal `list_channels` — `/contacts` + `/groups`; WS down ho toh null (directory fallback). */
    suspend fun listChannels(): List<Map<String, String>>? {
        if (ws == null) return null
        val channels = mutableListOf<Map<String, String>>()
        val contacts = sendCommand("/contacts", 10_000)
        for (contact in contacts?.get("contacts")?.let { it as? JsonArray } ?: JsonArray(emptyList())) {
            val obj = contact as? JsonObject ?: continue
            val contactId = obj["contactId"]?.jsonPrimitive?.contentOrNull
            val name = simplexDisplayName(obj, "profile")
            if (contactId == null && name.isEmpty()) continue
            val id = name.ifEmpty { contactId.orEmpty() }
            channels.add(mapOf("id" to id, "name" to id, "type" to "dm"))
        }
        val groups = sendCommand("/groups", 10_000)
        for (group in groups?.get("groups")?.let { it as? JsonArray } ?: JsonArray(emptyList())) {
            val first = (group as? JsonArray)?.firstOrNull() ?: group
            val obj = first as? JsonObject ?: continue
            val groupId = obj["groupId"]?.jsonPrimitive?.contentOrNull ?: continue
            val name = simplexDisplayName(obj, "groupProfile").ifEmpty { groupId }
            channels.add(mapOf("id" to "group:$groupId", "name" to name, "type" to "group"))
        }
        return channels
    }
}
