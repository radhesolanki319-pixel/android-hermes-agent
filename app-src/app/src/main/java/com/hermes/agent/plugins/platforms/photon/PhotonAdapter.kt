package com.hermes.agent.plugins.platforms.photon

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
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraInt
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import com.hermes.agent.plugins.platforms.splitTextChunks
import com.hermes.agent.plugins.platforms.stripMarkdownBasic

// Photon adapter — asal `plugins/platforms/photon/adapter.py`
// (1728 lines) ka native roop. Photon = iMessage (Spectrum) bridge.
// iMessage sirf Apple device par chalta hai, isliye asal adapter ek
// **Node spectrum-ts sidecar** par nirbhar hai: sidecar hi gRPC stream
// se Photon se judta hai; adapter sidecar se HTTP par baat karta hai
// (localhost `127.0.0.1:8789`, header `X-Hermes-Sidecar-Token`).
//
// Android form: **HTTP client + NDJSON inbound stream** — foreground
// service ke andar sidecar ka `/inbound` NDJSON stream khaao, send
// sidecar POST endpoints par karo. Sidecar khud phone par NAHI chal
// sakta (Node + gRPC + Apple ID login chahiye) — sidecar kisi Mac/host
// par chalna padta hai; `sidecar_port`/`sidecar_token` user config se.
// Sidecar na ho toh adapter FATAL (asal `connect()` sidecar ke bina
// fail hota hai jab autostart ON ho).
//
// Sidecar endpoints (asal `_sidecar_call` / `_sidecar_try`, sidecar/index.mjs route table):
//  - GET  `/inbound`  — NDJSON stream, har line ek inbound event:
//    `{messageId, space: {id, type: dm|group, phone}, sender: {id},
//     content: {type: text|attachment|voice|reaction|richlink|group|poll_option|read, ...},
//     isFromMe, ...}`
//  - POST `/healthz`  — sidecar health (15s interval monitor).
//  - POST `/probe`    — presence watchdog (600s interval, 3 hung -> respawn).
//  - POST `/send`     — `{"spaceId","text","format":"markdown"}` (format sirf markdown ON ho toh).
//  - POST `/send-richlink` — `{"spaceId","url"}` (URL-only message ke liye pehle).
//  - POST `/send-attachment` — `{spaceId, safePath, kind, name, mimeType, caption}`.
//  - POST `/send-poll` — `{"spaceId","title","options"}` (native clarify poll).
//  - POST `/react` / `/unreact` — `{spaceId, messageId, emoji}`.
//  - POST `/typing`   — `{"spaceId","state":"start"|"stop"}`.
//  - POST `/shutdown` — sidecar band karo (Android par nahi hota).
//  Error body: `{ok:false, error, error_class, retryable}`.
//  `SUPPORTS_MESSAGE_EDITING = false`, `supports_code_blocks = false`.
//
// Inbound normalize (asal `_normalize_content`):
//  - text -> text; richlink -> `title\nsummary\nurl`; group -> har
//    item ko jod kar; attachment/voice -> base64 `data` ho toh cache
//    karo (local file), warna `[Photon attachment received: name]` marker.
//  - Apne bheje messages (`isFromMe`) ignore — FFFC (fast-follow
//    false-correction) window ke andar aaye attachment ko alag se
//    handle karo.
//  - Group me `require_mention` gate — mention pattern na mile toh drop.
//  - Rich-link preview attachment (naam me marker) ko ignore karo.
//  - iMessage voice note CAF hoti hai (`.caf` / `audio/x-caf`).
//
// NOT DONE (imaandaari se):
//  - Sidecar autostart / spawn / reap (`subprocess.Popen`, PID scan,
//    zombie-stream detection) — Android par Node process spawn nahi
//    hota; sidecar ko host par khud chalana padta hai.
//  - Sidecar ka gRPC stream — sidecar ke andar hai, adapter ko nahi dikhta.
//  - Inbound attachment bytes cache karna (`_cache_inbound_attachment`)
//    — sidecar base64 `data` deta hai; yaha cache sirf naam/marker ke
//    roop me rakha hai, file write pending wiring hai.
//  - Tapback mapping (❤️👍👎😂‼️❓ -> native tapback) sidecar karta hai;
//    yaha sirf emoji string bheji jaati hai.

/** Asal constants. */
const val PHOTON_DEFAULT_SIDECAR_PORT = 8789
const val PHOTON_DEFAULT_SIDECAR_BIND = "127.0.0.1"
const val PHOTON_MAX_MESSAGE_LENGTH = 8000
const val PHOTON_SIDECAR_HEALTH_INTERVAL_SECONDS = 15L
const val PHOTON_PROBE_INTERVAL_SECONDS = 600.0
const val PHOTON_PROBE_MAX_FAILURES = 3
const val PHOTON_RICHLINK_PREVIEW_SUFFIX = ".pluginpayloadattachment"

/** Asal `PhotonAdapter` config — `sidecar_port`, `sidecar_token`, `project_id`/`project_secret` (sidecar ko chahiye), `require_mention`, `markdown`, `allowed_users` (E.164 phone). */
data class PhotonAdapterConfig(
    val sidecarPort: Int = PHOTON_DEFAULT_SIDECAR_PORT,
    val sidecarBind: String = PHOTON_DEFAULT_SIDECAR_BIND,
    val sidecarToken: String? = null,
    val projectId: String? = null,
    val projectSecret: String? = null,
    val requireMention: Boolean = false,
    val markdown: Boolean = true,
    val autostartSidecar: Boolean = true,
    val allowedUsers: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false
) {
    companion object {
        fun fromExtra(extra: Map<String, Any?>): PhotonAdapterConfig = PhotonAdapterConfig(
            sidecarPort = extraInt(extra, "sidecar_port", PHOTON_DEFAULT_SIDECAR_PORT),
            sidecarBind = extraString(extra, "sidecar_bind") ?: PHOTON_DEFAULT_SIDECAR_BIND,
            sidecarToken = extraString(extra, "sidecar_token"),
            projectId = extraString(extra, "project_id"),
            projectSecret = extraString(extra, "project_secret"),
            requireMention = extraBool(extra, "require_mention", false),
            markdown = extraBool(extra, "markdown", true),
            autostartSidecar = extraBool(extra, "sidecar_autostart", true),
            allowedUsers = extraString(extra, "allowed_users").orEmpty()
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            allowAllUsers = extraBool(extra, "allow_all_users", false)
        )
    }
}

/** Ek inbound Photon (iMessage) event. */
data class PhotonInboundEvent(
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

/** Asal `_richlink_url_from_content` — text/richlink/group se pehla URL. */
fun photonRichlinkUrlFromContent(content: JsonObject): String? {
    val ctype = content["type"]?.jsonPrimitive?.contentOrNull
    return when (ctype) {
        "text" -> photonUrlOnlyCandidate(content["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
        "richlink" -> photonUrlOnlyCandidate(content["url"]?.jsonPrimitive?.contentOrNull.orEmpty())
        "group" -> {
            val items = content["items"]?.jsonArray ?: return null
            for (item in items) {
                val c = (item as? JsonObject)?.get("content")?.jsonObject ?: continue
                val u = photonRichlinkUrlFromContent(c)
                if (u != null) return u
            }
            null
        }
        else -> null
    }
}

/** Asal `_url_only_candidate` — poora text ek hi URL ho toh wahi. */
fun photonUrlOnlyCandidate(text: String): String? {
    val t = text.trim()
    return if (t.startsWith("http://") || t.startsWith("https://")) {
        val first = t.split(Regex("\\s+")).firstOrNull()
        if (first == t) first else null
    } else null
}

/** Asal `_format_richlink_content` — title, summary, url ko line me jodo. */
fun photonFormatRichlinkContent(content: JsonObject): String {
    val url = content["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
    val title = content["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
    val summary = content["summary"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
    val parts = listOf(title, if (summary != title) summary else "", url).filter { it.isNotEmpty() }
    return if (parts.isEmpty()) "[Photon rich link received with no URL]" else parts.joinToString("\n")
}

/** Asal `_is_richlink_preview_attachment` — naam/id me preview marker. */
fun photonIsRichlinkPreviewAttachment(payload: JsonObject): Boolean {
    if (payload["type"]?.jsonPrimitive?.contentOrNull != "attachment") return false
    return listOf("name", "id").any {
        (payload[it]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            .contains(PHOTON_RICHLINK_PREVIEW_SUFFIX))
    }
}

/** Asal `_normalize_content` ka pure hissa — content JSON se (text, type, mediaUrls, mediaTypes). `read` drop hota hai (khaali text), `reaction` apne send par tapback ho toh `reaction:added:<emoji>` text banta hai, `poll_option` selected==false ho toh drop. */
fun photonNormalizeContent(content: JsonObject): PhotonNormalized {
    val ctype = content["type"]?.jsonPrimitive?.contentOrNull
    return when (ctype) {
        "text" -> PhotonNormalized(
            content["text"]?.jsonPrimitive?.contentOrNull.orEmpty(), "text", emptyList(), emptyList()
        )
        "richlink" -> PhotonNormalized(photonFormatRichlinkContent(content), "text", emptyList(), emptyList())
        "attachment", "voice" -> photonNormalizeBinaryPayload(content)
        "group" -> photonNormalizeGroupContent(content)
        "reaction" -> PhotonNormalized(
            "reaction:added:${content["emoji"]?.jsonPrimitive?.contentOrNull.orEmpty()}",
            "text", emptyList(), emptyList()
        )
        "poll_option" -> {
            val selected = content["selected"]?.jsonPrimitive?.contentOrNull == "true"
            if (!selected) PhotonNormalized("", "text", emptyList(), emptyList())
            else PhotonNormalized(
                content["title"]?.jsonPrimitive?.contentOrNull
                    ?: content["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                "text", emptyList(), emptyList()
            )
        }
        "read", "read_receipt" -> PhotonNormalized("", "text", emptyList(), emptyList())
        else -> PhotonNormalized("[Photon content type not handled: $ctype]", "text", emptyList(), emptyList())
    }
}

/** Asal default mention patterns — `hermes agent` ya `hermes` (wake word), group require_mention gate ke liye. */
fun photonDefaultMentionMatches(text: String): Boolean {
    val patterns = listOf(
        Regex("(?<![\\w@])@?hermes\\s+agent\\b[,;:\\-]?"),
        Regex("(?<![\\w@])@?hermes\\b[,;:\\-]?")
    )
    return patterns.any { it.containsMatchIn(text) }
}

data class PhotonNormalized(
    val text: String,
    val messageType: String,
    val mediaUrls: List<String>,
    val mediaTypes: List<String>
)

/** Asal `_normalize_binary_payload` — voice (CAF) ya attachment; base64 data ho toh marker + mime. */
fun photonNormalizeBinaryPayload(payload: JsonObject): PhotonNormalized {
    val isVoice = payload["type"]?.jsonPrimitive?.contentOrNull == "voice" ||
        payload["name"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase().endsWith(".caf") ||
        payload["mimeType"]?.jsonPrimitive?.contentOrNull == "audio/x-caf"
    val name = payload["name"]?.jsonPrimitive?.contentOrNull
        ?: if (isVoice) "voice" else "(unnamed)"
    val mime = payload["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val mtype = if (isVoice) "voice" else photonAttachmentMessageType(mime)
    val label = if (isVoice) "voice" else "attachment"
    val hasData = payload["data"]?.jsonPrimitive?.contentOrNull?.isNotEmpty() == true
    if (hasData) {
        // Cache file write pending wiring — abhi data URI marker ke roop me.
        return PhotonNormalized(
            "($label)", mtype, listOf("photon-inline:$name"),
            listOf(mime.ifEmpty { if (isVoice) "audio/mp4" else "application/octet-stream" })
        )
    }
    val duration = payload["duration"]?.jsonPrimitive?.contentOrNull
    val durationText = if (duration != null) ", duration: ${duration}s" else ""
    return PhotonNormalized(
        "[Photon $label received: $name (${mime.ifEmpty { "unknown MIME" }}$durationText)]",
        mtype, emptyList(), emptyList()
    )
}

fun photonAttachmentMessageType(mime: String): String = when {
    mime.startsWith("image/") -> "photo"
    mime.startsWith("video/") -> "video"
    mime.startsWith("audio/") -> "voice"
    else -> "document"
}

/** Asal `_normalize_group_content` — group ke items ko jod kar. */
fun photonNormalizeGroupContent(content: JsonObject): PhotonNormalized {
    val textParts = mutableListOf<String>()
    var mtype = "text"
    val mediaUrls = mutableListOf<String>()
    val mediaTypes = mutableListOf<String>()
    val items = content["items"]?.jsonArray ?: JsonArray(emptyList())
    for (item in items) {
        val itemContent = (item as? JsonObject)?.get("content")?.jsonObject ?: continue
        when (itemContent["type"]?.jsonPrimitive?.contentOrNull) {
            "attachment", "voice" -> {
                val n = photonNormalizeBinaryPayload(itemContent)
                if (mtype == "text") mtype = n.messageType
                mediaUrls.addAll(n.mediaUrls)
                mediaTypes.addAll(n.mediaTypes)
                if (n.mediaUrls.isEmpty()) textParts.add(n.text)
            }
            "text" -> textParts.add(itemContent["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
            "richlink" -> textParts.add(photonFormatRichlinkContent(itemContent))
            else -> {
                val t = itemContent["type"]?.jsonPrimitive?.contentOrNull
                if (t != null) textParts.add("[Photon content type not handled: $t]")
            }
        }
    }
    if (mediaUrls.isNotEmpty() && mtype == "text") mtype = "document"
    val text = textParts.filter { it.isNotEmpty() }.joinToString("\n").trim()
    return PhotonNormalized(
        text.ifEmpty { if (mediaUrls.isNotEmpty()) "(attachment)" else "[Photon empty group received]" },
        mtype, mediaUrls, mediaTypes
    )
}

/** Asal `_mention_gate_text` — group require_mention gate ke liye sirf text (bina media decode). */
fun photonMentionGateText(content: JsonObject): String {
    return when (content["type"]?.jsonPrimitive?.contentOrNull) {
        "text" -> content["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        "richlink" -> photonFormatRichlinkContent(content)
        "group" -> {
            val items = content["items"]?.jsonArray ?: return ""
            items.mapNotNull { (it as? JsonObject)?.get("content")?.jsonObject }
                .map { photonMentionGateText(it) }.filter { it.isNotEmpty() }.joinToString("\n")
        }
        else -> ""
    }
}

/** Asal `_dispatch_inbound` ka pure hissa — sidecar event JSON se inbound event, ya null. Khaali normalize (read / unselected poll) drop hota hai; allowlist ho toh sender phone usme hona chahiye. */
fun photonParseInboundEvent(
    event: JsonObject,
    requireMention: Boolean,
    mentionMatches: (String) -> Boolean = ::photonDefaultMentionMatches,
    allowedUsers: Set<String> = emptySet(),
    allowAllUsers: Boolean = false
): PhotonInboundEvent? {
    val space = event["space"]?.jsonObject ?: return null
    val spaceId = space["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (spaceId.isEmpty()) return null
    val chatType = if (space["type"]?.jsonPrimitive?.contentOrNull == "group") "group" else "dm"
    val sender = event["sender"]?.jsonObject
    val senderId = sender?.get("id")?.jsonPrimitive?.contentOrNull
        ?: space["phone"]?.jsonPrimitive?.contentOrNull ?: spaceId
    val senderName = sender?.get("name")?.jsonPrimitive?.contentOrNull ?: senderId
    if (!allowAllUsers && allowedUsers.isNotEmpty()) {
        val phone = space["phone"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (senderId !in allowedUsers && phone !in allowedUsers) return null
    }
    val messageId = event["messageId"]?.jsonPrimitive?.contentOrNull
        ?: event["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val isFromMe = event["isFromMe"]?.jsonPrimitive?.contentOrNull == "true" ||
        (event["fromMe"]?.jsonPrimitive?.contentOrNull == "true")
    if (isFromMe) return null
    val content = event["content"]?.jsonObject ?: return null
    val ctype = content["type"]?.jsonPrimitive?.contentOrNull
    if (ctype == "attachment" && photonIsRichlinkPreviewAttachment(content)) return null
    if (chatType == "group" && requireMention) {
        if (!mentionMatches(photonMentionGateText(content))) return null
    }
    val normalized = photonNormalizeContent(content)
    if (normalized.text.isEmpty() && normalized.mediaUrls.isEmpty()) return null
    return PhotonInboundEvent(
        text = normalized.text, chatId = spaceId, chatName = spaceId,
        chatType = chatType, userId = senderId, userName = senderName,
        messageId = messageId, isGroup = chatType == "group",
        mediaUrls = normalized.mediaUrls, mediaTypes = normalized.mediaTypes,
        rawMessage = event
    )
}

/** Asal `_normalize_chat_key` — DM GUID (`any;-;+1555...`) aur bare E.164 ek hi space. */
fun photonNormalizeChatKey(chatId: String?): String? {
    if (chatId.isNullOrEmpty()) return null
    return chatId.substringAfterLast(";").trim().ifEmpty { chatId }
}

/** Asal `format_message` / `_sidecar_payload_text` — markdown verbatim sirf tab jab markdown ON ho AUR text me URL na ho; warna strip (link target rakho). */
fun photonFormatMessage(content: String, markdownEnabled: Boolean): String {
    val hasUrl = content.contains("http://") || content.contains("https://")
    return if (markdownEnabled && !hasUrl) content else stripMarkdownBasic(content)
}

class PhotonAdapter(
    private val config: PhotonAdapterConfig,
    private val onMessage: suspend (PhotonInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private var inboundJob: Job? = null
    private var healthJob: Job? = null
    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set
    private val sentMessageIds = LinkedHashSet<String>()
    private val lastInboundByChat = LinkedHashMap<String, String>()
    // Asal dedup — MessageDeduplicator(max_size=4000, ttl=48h), at-least-once gRPC stream ke liye.
    private val dedup = com.hermes.agent.plugins.platforms.PlatformDedup(maxSize = 4000, ttlSeconds = 48 * 3600)

    private fun sidecarUrl(path: String): String =
        "http://${config.sidecarBind}:${config.sidecarPort}$path"

    private fun sidecarHeaders(): Map<String, String> {
        val token = config.sidecarToken
        return if (!token.isNullOrEmpty()) mapOf("X-Hermes-Sidecar-Token" to token) else emptyMap()
    }

    /**
     * Asal `connect()` — sidecar `/healthz` probe; fail ho toh FATAL
     * (autostart Android par nahi hota, isliye sidecar pehle se chal
     * raha hona chahiye). Phir inbound NDJSON loop + health monitor.
     */
    suspend fun connect(): Boolean {
        state = PlatformConnectionState.CONNECTING
        val probe = runCatching {
            sidecarCall("/healthz", buildJsonObject { })
        }.getOrNull()
        if (probe == null) {
            state = PlatformConnectionState.FATAL
            fatalError = "photon_sidecar_unreachable"
            Log.w("PhotonAdapter", "sidecar unreachable at ${sidecarUrl("")}")
            return false
        }
        state = PlatformConnectionState.CONNECTED
        inboundJob = scope.launch { inboundLoop() }
        healthJob = scope.launch { healthMonitor() }
        return true
    }

    fun disconnect() {
        inboundJob?.cancel()
        healthJob?.cancel()
        inboundJob = null
        healthJob = null
        job.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal `_inbound_loop` — GET `/inbound` NDJSON, line-by-line; drop ho toh dobara kholo. */
    private suspend fun inboundLoop() {
        var backoff = 2L
        while (job.isActive) {
            try {
                val reqBuilder = Request.Builder().url(sidecarUrl("/inbound")).get()
                sidecarHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
                http.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w("PhotonAdapter", "inbound HTTP ${resp.code}")
                        return@use
                    }
                    backoff = 2L
                    state = PlatformConnectionState.CONNECTED
                    val source = resp.body?.source() ?: return@use
                    while (job.isActive) {
                        val line = try { source.readUtf8Line() ?: break } catch (_: Exception) { break }
                        if (line.isBlank()) continue
                        val obj = runCatching {
                            PlatformJson.parseToJsonElement(line) as? JsonObject
                        }.getOrNull() ?: continue
                        val mid = obj["messageId"]?.jsonPrimitive?.contentOrNull
                            ?: obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (mid.isNotEmpty() && !dedup.remember(mid)) continue
                        val ev = photonParseInboundEvent(
                            obj, config.requireMention,
                            ::photonDefaultMentionMatches,
                            config.allowedUsers, config.allowAllUsers
                        ) ?: continue
                        photonNormalizeChatKey(ev.chatId)?.let { key ->
                            if (ev.messageId.isNotEmpty()) lastInboundByChat[key] = ev.messageId
                        }
                        onMessage(ev)
                    }
                }
            } catch (e: Exception) {
                Log.w("PhotonAdapter", "inbound loop: ${e.message}")
            }
            if (!job.isActive) break
            delay(backoff * 1000)
            backoff = minOf(backoff * 2, 60L)
        }
    }

    /** Asal `_monitor_sidecar_health` — har 15s `/healthz`; fail ho toh DEGRADED. Har 600s `/probe` (presence watchdog — sirf hung verdict ginte hain, 3 lagatar ho toh respawn; respawn Android par nahi hota, isliye FATAL log). */
    private suspend fun healthMonitor() {
        var ticks = 0
        var probeFailures = 0
        while (job.isActive) {
            delay(PHOTON_SIDECAR_HEALTH_INTERVAL_SECONDS * 1000)
            ticks++
            val ok = runCatching { sidecarCall("/healthz", buildJsonObject { }) }.isSuccess
            if (!ok && state == PlatformConnectionState.CONNECTED) {
                state = PlatformConnectionState.DEGRADED
                Log.w("PhotonAdapter", "sidecar health check failed")
            } else if (ok && state == PlatformConnectionState.DEGRADED) {
                state = PlatformConnectionState.CONNECTED
            }
            if (ticks % 40 == 0) {
                val probeOk = runCatching { sidecarCall("/probe", buildJsonObject { }) }.isSuccess
                if (!probeOk) {
                    probeFailures++
                    Log.w("PhotonAdapter", "sidecar probe hung ($probeFailures/3)")
                    if (probeFailures >= PHOTON_PROBE_MAX_FAILURES) {
                        state = PlatformConnectionState.FATAL
                        fatalError = "photon_sidecar_stream_hung"
                        Log.w("PhotonAdapter", "sidecar stream hung — respawn needs host-side restart")
                        return
                    }
                } else {
                    probeFailures = 0
                }
            }
        }
    }

    /** Asal `_sidecar_call` — POST JSON sidecar endpoint, jawab JsonObject. */
    suspend fun sidecarCall(path: String, body: JsonObject): JsonObject {
        val result = platformPostJson(
            http, sidecarUrl(path),
            PlatformJson.encodeToString(JsonObject.serializer(), body), sidecarHeaders()
        )
        val ok = result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Ok
            ?: throw IllegalStateException("photon sidecar $path failed: $result")
        return runCatching { PlatformJson.parseToJsonElement(ok.body) as? JsonObject }
            .getOrNull() ?: JsonObject(emptyMap())
    }

    /** Asal `_sidecar_try` — best-effort POST, fail ho toh false. */
    suspend fun sidecarTry(path: String, body: JsonObject): Boolean =
        runCatching { sidecarCall(path, body); true }.getOrDefault(false)

    /**
     * Asal `send()` / `_sidecar_send` — URL-only message pehle
     * `POST /send-richlink {"spaceId","url"}` (fail ho toh plain text);
     * warna `POST /send {"spaceId","text","format":"markdown"}`
     * (format sirf jab markdown ON ho). Retryable galti par plain-text
     * fallback. Error body `{ok:false, error, error_class, retryable}`.
     */
    suspend fun send(chatId: String, content: String): Boolean {
        val urlOnly = photonUrlOnlyCandidate(content.trim())
        if (urlOnly != null) {
            val rich = runCatching {
                sidecarCall("/send-richlink", buildJsonObject {
                    put("spaceId", chatId)
                    put("url", urlOnly)
                })
            }.getOrNull()
            if (rich != null && rich["ok"]?.jsonPrimitive?.contentOrNull != "false") {
                rich["messageId"]?.jsonPrimitive?.contentOrNull?.let { sentMessageIds.add(it) }
                return true
            }
        }
        val formatted = photonFormatMessage(content, config.markdown)
            .take(PHOTON_MAX_MESSAGE_LENGTH)
        val body = buildJsonObject {
            put("spaceId", chatId)
            put("text", formatted)
            if (config.markdown) put("format", "markdown")
        }
        val result = runCatching { sidecarCall("/send", body) }.getOrNull()
        if (result != null) {
            val ok = result["ok"]?.jsonPrimitive?.contentOrNull != "false" &&
                result["success"]?.jsonPrimitive?.contentOrNull != "false"
            if (ok) {
                result["messageId"]?.jsonPrimitive?.contentOrNull?.let { sentMessageIds.add(it) }
                return true
            }
            val retryable = result["retryable"]?.jsonPrimitive?.contentOrNull != "false"
            val errorClass = result["error_class"]?.jsonPrimitive?.contentOrNull
            if (!retryable || errorClass in setOf("auth_or_config", "target_not_allowed")) return false
        }
        // Plain-text fallback — markdown/richlink ke bina dobara.
        val fallback = buildJsonObject {
            put("spaceId", chatId)
            put("text", photonFormatMessage(content, false).take(PHOTON_MAX_MESSAGE_LENGTH))
        }
        return runCatching {
            val r = sidecarCall("/send", fallback)
            r["ok"]?.jsonPrimitive?.contentOrNull != "false" &&
                r["success"]?.jsonPrimitive?.contentOrNull != "false"
        }.getOrDefault(false)
    }

    /** Asal `send_clarify` — native poll `POST /send-poll {"spaceId","title","options"}` (kam se kam 2 options); fail ho toh numbered text. */
    suspend fun sendClarify(chatId: String, question: String, choices: List<String>): Boolean {
        if (choices.size < 2) {
            val numbered = choices.mapIndexed { i, c -> "${i + 1}. $c" }.joinToString("\n")
            return send(chatId, "$question\n$numbered")
        }
        val body = buildJsonObject {
            put("spaceId", chatId)
            put("title", question.take(PHOTON_MAX_MESSAGE_LENGTH))
            put("options", JsonArray(choices.map { JsonPrimitive(it) }))
        }
        return runCatching {
            val r = sidecarCall("/send-poll", body)
            r["ok"]?.jsonPrimitive?.contentOrNull != "false"
        }.getOrDefault(false)
    }

    /** Asal `send_image`/`send_document` — sidecar `POST /send-attachment` (`_attachment_body`: spaceId, path, kind, name, mimeType, caption). */
    suspend fun sendAttachment(
        chatId: String, filePath: String, kind: String,
        name: String? = null, mimeType: String? = null, caption: String? = null
    ): Boolean {
        val body = buildJsonObject {
            put("spaceId", chatId)
            put("safePath", filePath)
            put("kind", kind)
            name?.let { put("name", it) }
            mimeType?.let { put("mimeType", it) }
            caption?.let { put("caption", it) }
        }
        return sidecarTry("/send-attachment", body)
    }

    /** Asal `send_typing` — `POST /typing {"spaceId","state":"start"|"stop"}`, best-effort. */
    suspend fun sendTyping(chatId: String) {
        sidecarTry("/typing", buildJsonObject {
            put("spaceId", chatId)
            put("state", "start")
        })
    }

    /** Asal `stop_typing`. */
    suspend fun stopTyping(chatId: String) {
        sidecarTry("/typing", buildJsonObject {
            put("spaceId", chatId)
            put("state", "stop")
        })
    }

    /** Asal `add_reaction` — tapback; target na ho toh latest inbound. */
    suspend fun addReaction(chatId: String, emoji: String, messageId: String? = null): Boolean {
        val target = messageId
            ?: photonNormalizeChatKey(chatId)?.let { lastInboundByChat[it] }
            ?: return false
        return sidecarTry("/react", buildJsonObject {
            put("spaceId", chatId)
            put("messageId", target)
            put("emoji", emoji)
        })
    }

    /** Asal `remove_reaction` — tapback wapas lo (best-effort). */
    suspend fun removeReaction(chatId: String, messageId: String? = null): Boolean {
        val target = messageId
            ?: photonNormalizeChatKey(chatId)?.let { lastInboundByChat[it] }
            ?: return false
        return sidecarTry("/unreact", buildJsonObject {
            put("spaceId", chatId)
            put("messageId", target)
        })
    }

    /** Asal `get_chat_info` — `space.id` opaque hai, isliye conservative. */
    fun getChatInfo(chatId: String): Map<String, String> =
        mapOf("name" to chatId, "type" to "dm", "id" to chatId)
}
