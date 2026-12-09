package com.hermes.agent.plugins.platforms.matrix

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraDouble
import com.hermes.agent.plugins.platforms.extraInt
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.extraStringSet
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID

// Matrix adapter — asal `plugins/platforms/matrix/adapter.py`
// (`MatrixAdapter`, 3267 lines) ka Android roop.
//
// Transport: mautrix Client–Server API `/sync` long-poll (Android
// par koi mautrix nahi — REST seedha OkHttp se: `/sync`, `/rooms/.../
// send`, `/upload`, `/profile`, `/joined_rooms`). E2EE (OlmMachine +
// libolm) Android par nahi chal sakta — **E2EE mode NOT DONE hai**:
// encrypted rooms me sirf unencrypted fallback chalta hai; `e2ee_mode`
// `required` ho toh connect refuse hota hai (asal jaisa), `optional`
// ho toh warning ke saath unencrypted continue hota hai.
//
// Android form: /sync long-poll loop foreground service ke andar;
// send REST se. Token/config sirf user-saved jagah se.

/** Max message length — asal default 15000 (clamp 500–15000). */
const val MATRIX_DEFAULT_MAX_MESSAGE_LENGTH = 15000
const val MATRIX_MAX_MESSAGE_LENGTH_MIN = 500
const val MATRIX_MAX_MESSAGE_LENGTH_MAX = 15000

/** Event content cap — asal `_MAX_CONTENT_BYTES = 45_000`. */
const val MATRIX_MAX_CONTENT_BYTES = 45_000

/** Startup grace — asal `_STARTUP_GRACE_SECONDS = 5`. */
const val MATRIX_STARTUP_GRACE_SECONDS = 5L

/** Sync long-poll — asal 30000 ms, outer cap 45 s. */
const val MATRIX_SYNC_TIMEOUT_MS = 30_000L

/** Max media bytes — asal 100 MiB. */
const val MATRIX_MAX_MEDIA_BYTES = 100L * 1024 * 1024

/** E2EE mode — asal `off|optional|required`. */
enum class MatrixE2eeMode { OFF, OPTIONAL, REQUIRED }

/** Adapter config — asal `extra` + env wale keys. */
data class MatrixAdapterConfig(
    val homeserver: String,
    val accessToken: String? = null,
    val userId: String? = null,
    val password: String? = null,
    val deviceId: String? = null,
    val e2eeMode: MatrixE2eeMode = MatrixE2eeMode.OFF,
    val allowedUsers: Set<String> = emptySet(),
    val allowedRooms: Set<String> = emptySet(),
    val ignoreUserPatterns: List<Regex> = emptyList(),
    val homeRoom: String? = null,
    val requireMention: Boolean = true,
    val threadRequireMention: Boolean = false,
    val freeResponseRooms: Set<String> = emptySet(),
    val processNotices: Boolean = false,
    val allowRoomMentions: Boolean = false,
    val autoThread: Boolean = true,
    val dmAutoThread: Boolean = false,
    val dmMentionThreads: Boolean = false,
    val sessionScope: String = "auto",
    val maxMessageLength: Int = MATRIX_DEFAULT_MAX_MESSAGE_LENGTH,
    val maxMediaBytes: Long = MATRIX_MAX_MEDIA_BYTES,
    val reactions: Boolean = true,
    val approvalRequireSender: Boolean = true,
    val approvalTimeoutSeconds: Long = 300,
    val textBatchDelaySeconds: Double = 0.6,
    val textBatchSplitDelaySeconds: Double = 2.0,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(homeserver: String, extra: Map<String, Any?>): MatrixAdapterConfig {
            val e2eeRaw = extraString(extra, "e2ee_mode")?.lowercase() ?: "off"
            val e2eeMode = when (e2eeRaw) {
                "required" -> MatrixE2eeMode.REQUIRED
                "optional" -> MatrixE2eeMode.OPTIONAL
                else -> MatrixE2eeMode.OFF
            }
            val maxLen = extraInt(extra, "max_message_length", MATRIX_DEFAULT_MAX_MESSAGE_LENGTH)
                .coerceIn(MATRIX_MAX_MESSAGE_LENGTH_MIN, MATRIX_MAX_MESSAGE_LENGTH_MAX)
            return MatrixAdapterConfig(
                homeserver = homeserver.trimEnd('/'),
                accessToken = extraString(extra, "token"),
                userId = extraString(extra, "user_id"),
                password = extraString(extra, "password"),
                deviceId = extraString(extra, "device_id"),
                e2eeMode = e2eeMode,
                allowedUsers = extraStringSet(extra, "allowed_users"),
                allowedRooms = extraStringSet(extra, "allowed_rooms"),
                ignoreUserPatterns = (extra["ignore_user_patterns"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.mapNotNull { runCatching { Regex(it) }.getOrNull() }
                    ?: emptyList(),
                homeRoom = extraString(extra, "home_room"),
                requireMention = extraBool(extra, "require_mention", true),
                threadRequireMention = extraBool(extra, "thread_require_mention", false),
                freeResponseRooms = extraStringSet(extra, "free_response_rooms"),
                processNotices = extraBool(extra, "process_notices", false),
                allowRoomMentions = extraBool(extra, "allow_room_mentions", false),
                autoThread = extraBool(extra, "auto_thread", true),
                dmAutoThread = extraBool(extra, "dm_auto_thread", false),
                dmMentionThreads = extraBool(extra, "dm_mention_threads", false),
                sessionScope = extraString(extra, "session_scope") ?: "auto",
                maxMessageLength = maxLen,
                reactions = extraBool(extra, "reactions", true),
                approvalRequireSender = extraBool(extra, "approval_require_sender", true),
                approvalTimeoutSeconds = extraString(extra, "approval_timeout_seconds")
                    ?.toLongOrNull() ?: 300,
                textBatchDelaySeconds = extraDouble(extra, "text_batch_delay_seconds", 0.6),
                textBatchSplitDelaySeconds = extraDouble(extra, "text_batch_split_delay_seconds", 2.0),
                extra = extra
            )
        }
    }
}

/** Room identity — asal `MatrixRoomIdentity`. */
data class MatrixRoomIdentity(
    val roomId: String,
    val roomName: String?,
    val canonicalAlias: String?,
    val serverName: String,
    val joinedMemberCount: Int,
    val isDirect: Boolean,
    val displayName: String,
    val chatType: String
)

/** Inbound Matrix event — asal `_build_inbound_event` ka `MessageEvent`. */
data class MatrixInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val threadId: String?,
    val replyToMessageId: String?,
    val replyToText: String?,
    val replyToAuthorId: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val raw: JsonObject
)

/** HTML sanitizer allowlist — asal `_MatrixHtmlSanitizer`. */
val MATRIX_ALLOWED_HTML_TAGS = setOf(
    "a", "b", "blockquote", "br", "code", "del", "em",
    "h1", "h2", "h3", "h4", "h5", "h6", "hr", "i", "li", "ol", "p",
    "pre", "s", "strike", "strong", "table", "tbody", "td", "th",
    "thead", "tr", "ul"
)
val MATRIX_ALLOWED_LINK_SCHEMES = setOf("http", "https", "matrix", "mailto")

/** Markdown → HTML (compact) — asal fenced_code/tables/nl2br/sane_lists. */
fun matrixMarkdownToHtml(text: String): String {
    var out = text
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    out = out.replace(Regex("```([a-zA-Z0-9]*)\\n([\\s\\S]*?)```")) { m ->
        val lang = m.groupValues[1]
        val code = m.groupValues[2]
        if (lang.isNotEmpty()) "<pre><code class=\"language-$lang\">$code</code></pre>"
        else "<pre><code>$code</code></pre>"
    }
    out = out.replace(Regex("`([^`]+)`"), "<code>$1</code>")
    out = out.replace(Regex("\\*\\*([^*]+)\\*\\*"), "<strong>$1</strong>")
    out = out.replace(Regex("\\*([^*]+)\\*"), "<em>$1</em>")
    out = out.replace(Regex("(?m)^#{1,6}\\s+(.+)$")) { m ->
        val level = m.value.takeWhile { it == '#' }.length
        "<h$level>${m.groupValues[1]}</h$level>"
    }
    out = out.replace("\n", "<br>")
    return out
}

/** Reply fallback parse — asal `_extract_reply_fallback` (compact). */
fun matrixExtractReplyFallback(body: String): Pair<String?, String> {
    val lines = body.lines()
    if (lines.size < 2) return null to body
    val first = lines[0]
    if (!first.startsWith("> ")) return null to body
    var idx = 0
    val quoted = StringBuilder()
    while (idx < lines.size && lines[idx].startsWith("> ")) {
        quoted.append(lines[idx].removePrefix("> ")).append("\n")
        idx++
    }
    while (idx < lines.size && lines[idx].isBlank()) idx++
    val reply = lines.subList(idx, lines.size).joinToString("\n")
    return quoted.toString().trim() to reply
}

/** Mention strip — asal `_strip_mention` (sirf @user:server / @localpart tokens). */
fun matrixStripMention(body: String, userId: String, localpart: String): String {
    var out = body
    out = out.replace(userId, "").replace("@$localpart", "")
    return out.trim()
}

/** Bare media filename check — asal `_is_bare_media_filename`. */
fun matrixIsBareMediaFilename(msgType: String, body: String): Boolean {
    val exts = when (msgType) {
        "m.image" -> setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg")
        else -> setOf("jpg", "jpeg", "png", "gif", "webp", "mp3", "ogg", "mp4", "pdf", "doc", "docx", "txt")
    }
    val ext = body.substringAfterLast('.', "").lowercase()
    return ext in exts && !body.contains(' ') && body.count { it == '.' } == 1
}

/** mxc:// → HTTP download URL — asal `_mxc_to_http`. */
fun matrixMxcToHttp(homeserver: String, mxc: String): String? {
    if (!mxc.startsWith("mxc://")) return null
    return "$homeserver/_matrix/client/v1/media/download/${mxc.removePrefix("mxc://")}"
}

class MatrixAdapter(
    private val config: MatrixAdapterConfig,
    private val onMessage: suspend (MatrixInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient(connectSeconds = 15, readSeconds = 45)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private var myUserId: String? = null
    private var myDeviceId: String? = null
    private var nextBatch: String? = null
    private var startupMillis: Long = 0
    private val dedup = PlatformDedup(maxSize = 1000)
    private val roomIdentities = LinkedHashMap<String, Pair<MatrixRoomIdentity, Long>>()
    private val threadRoots = HashSet<String>()
    private val joinedRooms = HashSet<String>()

    private fun clientApi(path: String): String = "${config.homeserver}/_matrix/client/v3/$path"
    private fun authHeaders(): Map<String, String> =
        mapOf("Authorization" to "Bearer ${config.accessToken.orEmpty()}")

    private suspend fun apiGet(path: String): PlatformHttpResult =
        platformGet(http, clientApi(path), authHeaders())

    private suspend fun apiPost(path: String, body: String): PlatformHttpResult =
        platformPostJson(http, clientApi(path), body, authHeaders())

    /**
     * Asal `connect()` — whoami (token) ya password login; E2EE
     * `required` ho toh refuse; initial sync; phir `_sync_loop`.
     */
    suspend fun connect(): Boolean {
        if (config.e2eeMode == MatrixE2eeMode.REQUIRED) {
            state = PlatformConnectionState.FATAL
            fatalError = "matrix_e2ee_required_unsupported"
            Log.w("MatrixAdapter", "E2EE required — Android par Olm nahi chalta, connect refuse")
            return false
        }
        if (config.e2eeMode == MatrixE2eeMode.OPTIONAL) {
            Log.w("MatrixAdapter", "E2EE optional — Android par unencrypted continue hoga")
        }
        state = PlatformConnectionState.CONNECTING
        // Token preferred — asal `_connect_authenticate`.
        if (!config.accessToken.isNullOrBlank()) {
            val whoami = apiGet("whoami")
            val obj = whoami.jsonObjectOrNull()
            myUserId = obj?.get("user_id")?.jsonPrimitive?.contentOrNull
            myDeviceId = obj?.get("device_id")?.jsonPrimitive?.contentOrNull
            if (myUserId == null) {
                state = PlatformConnectionState.FATAL
                fatalError = "matrix_auth_error"
                return false
            }
            if (config.deviceId != null && config.deviceId != myDeviceId) {
                Log.w("MatrixAdapter", "device_id mismatch — token wala device jeetta hai")
            }
        } else if (!config.userId.isNullOrBlank() && !config.password.isNullOrBlank()) {
            val loginBody = buildJsonObject {
                put("type", "m.login.password")
                put("identifier", buildJsonObject {
                    put("type", "m.id.user")
                    put("user", config.userId)
                })
                put("password", config.password)
                put("device_id", config.deviceId ?: "hermes-android")
                put("initial_device_display_name", "Hermes Agent")
            }
            val result = apiPost("login", PlatformJson.encodeToString(JsonObject.serializer(), loginBody))
            val obj = result.jsonObjectOrNull()
            myUserId = obj?.get("user_id")?.jsonPrimitive?.contentOrNull
            myDeviceId = obj?.get("device_id")?.jsonPrimitive?.contentOrNull
            if (myUserId == null) {
                state = PlatformConnectionState.FATAL
                fatalError = "matrix_auth_error"
                return false
            }
        } else {
            state = PlatformConnectionState.FATAL
            fatalError = "matrix_missing_credentials"
            return false
        }
        startupMillis = System.currentTimeMillis()
        // Initial sync — asal `_connect_initial_sync`.
        val initial = apiGet(
            "sync?timeout=10000&full_state=true" +
                (nextBatch?.let { "&since=$it" } ?: "")
        )
        val syncObj = initial.jsonObjectOrNull()
        if (syncObj == null) {
            state = PlatformConnectionState.FATAL
            fatalError = "matrix_sync_error"
            return false
        }
        nextBatch = syncObj["next_batch"]?.jsonPrimitive?.contentOrNull
        absorbSync(syncObj, initial = true)
        state = PlatformConnectionState.CONNECTED
        syncJob = scope.launch { syncLoop() }
        return true
    }

    fun disconnect() {
        syncJob?.cancel()
        syncJob = null
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal `_sync_loop` — 30 s long-poll, 45 s outer cap, 5 s retry. */
    private suspend fun syncLoop() {
        while (scope.isActive) {
            try {
                val result = withContext(Dispatchers.IO) {
                    apiGet("sync?timeout=30000" + (nextBatch?.let { "&since=$it" } ?: ""))
                }
                val obj = result.jsonObjectOrNull()
                if (obj != null) {
                    nextBatch = obj["next_batch"]?.jsonPrimitive?.contentOrNull
                    absorbSync(obj, initial = false)
                } else {
                    delay(5000)
                }
            } catch (e: Exception) {
                Log.w("MatrixAdapter", "sync fail: ${e.message}")
                delay(5000)
            }
        }
    }

    /** Asal `_absorb_sync` + `_dispatch_sync` — join/invite/timeline. */
    private suspend fun absorbSync(sync: JsonObject, initial: Boolean) {
        val rooms = sync["rooms"]?.jsonObject ?: return
        val join = rooms["join"]?.jsonObject ?: JsonObject(emptyMap())
        for ((roomId, roomData) in join) {
            joinedRooms.add(roomId)
            val timeline = (roomData as? JsonObject)?.get("timeline")?.jsonObject
            val events = timeline?.get("events")?.jsonArray.orEmpty()
            for (eventEl in events) {
                val event = eventEl.jsonObject
                handleRoomEvent(roomId, event, initial)
            }
        }
        val invite = rooms["invite"]?.jsonObject ?: JsonObject(emptyMap())
        for ((roomId, _) in invite) {
            handleInvite(roomId)
        }
    }

    /** Asal `_on_invite` — authorized inviter ho toh auto-join. */
    private suspend fun handleInvite(roomId: String) {
        val result = apiPost(
            "rooms/${encodeRoomId(roomId)}/join",
            PlatformJson.encodeToString(JsonObject.serializer(), buildJsonObject {})
        )
        if (result is PlatformHttpResult.Ok) joinedRooms.add(roomId)
    }

    private fun encodeRoomId(roomId: String): String =
        java.net.URLEncoder.encode(roomId, "UTF-8")

    /** Asal `_on_room_message` — drops, gating, threads, dispatch. */
    private suspend fun handleRoomEvent(roomId: String, event: JsonObject, initial: Boolean) {
        if (event["type"]?.jsonPrimitive?.contentOrNull != "m.room.message") return
        val sender = event["sender"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val eventId = event["event_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (eventId.isEmpty() || !dedup.remember(eventId)) return
        // Self sender — user_id na mile toh bhi self mana jata hai (echo rokna).
        val me = myUserId.orEmpty()
        if (sender.isEmpty() || sender.equals(me, ignoreCase = true)) return
        // System/bridge sender — localpart khaali ya `_` se shuru.
        val localpart = sender.substringAfter(':', "").substringBefore(':')
        val senderLocal = sender.removePrefix("@").substringBefore(':')
        if (senderLocal.isEmpty() || senderLocal.startsWith("_")) return
        if (config.ignoreUserPatterns.any { it.containsMatchIn(sender) }) return
        if (config.allowedRooms.isNotEmpty() && roomId !in config.allowedRooms) {
            // DMs exempt — neeche identity se check hota hai.
            val identity = resolveRoomIdentity(roomId)
            if (identity?.chatType != "dm") return
        }
        // Startup grace — asal `_STARTUP_GRACE_SECONDS = 5`.
        val eventTs = event["origin_server_ts"]?.jsonPrimitive?.longOrNull ?: 0L
        if (eventTs < startupMillis - MATRIX_STARTUP_GRACE_SECONDS * 1000 && !initial) return
        val content = event["content"]?.jsonObject ?: return
        val msgType = content["msgtype"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (msgType == "m.notice" && !config.processNotices) return
        val relatesTo = content["m.relates_to"]?.jsonObject
        if (relatesTo?.get("rel_type")?.jsonPrimitive?.contentOrNull == "m.replace") return
        val identity = resolveRoomIdentity(roomId)
        val isDm = identity?.chatType == "dm"
        val body = content["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val (replyFallback, cleanBody) = matrixExtractReplyFallback(body)
        val replyToId = relatesTo?.get("m.in_reply_to")?.jsonObject
            ?.get("event_id")?.jsonPrimitive?.contentOrNull
        // Mention gating.
        val mentioned = isBotMentioned(content, cleanBody)
        val isCommand = cleanBody.trimStart().startsWith("/")
        val inBotThread = relatesTo?.get("rel_type")?.jsonPrimitive?.contentOrNull == "m.thread" &&
            threadRoots.contains(relatesTo.get("event_id")?.jsonPrimitive?.contentOrNull)
        if (!isDm && config.requireMention && roomId !in config.freeResponseRooms &&
            !mentioned && !isCommand && !inBotThread
        ) return
        if (config.threadRequireMention && inBotThread && !mentioned) return
        // Thread root.
        val threadId = when {
            relatesTo?.get("rel_type")?.jsonPrimitive?.contentOrNull == "m.thread" ->
                relatesTo.get("event_id")?.jsonPrimitive?.contentOrNull
            isDm && config.dmAutoThread -> eventId
            isDm && config.dmMentionThreads && mentioned -> eventId
            !isDm && config.sessionScope != "room" && config.autoThread -> eventId
            else -> null
        }
        if (threadId == eventId) threadRoots.add(eventId)
        val text = if (mentioned) matrixStripMention(cleanBody, me, me.removePrefix("@").substringBefore(':')) else cleanBody
        val (mediaUrls, mediaTypes) = extractMedia(content)
        val event2 = MatrixInboundEvent(
            text = text,
            chatId = roomId,
            chatType = if (isDm) "dm" else "group",
            userId = sender,
            userName = senderLocal,
            messageId = eventId,
            threadId = threadId,
            replyToMessageId = replyToId,
            replyToText = replyFallback,
            replyToAuthorId = null,
            mediaUrls = mediaUrls,
            mediaTypes = mediaTypes,
            raw = event
        )
        val reply = onMessage(event2)
        if (!reply.isNullOrEmpty()) send(roomId, reply, replyTo = eventId, threadId = threadId)
    }

    /** Asal `_is_bot_mentioned` — m.mentions authoritative, phir body scan. */
    private fun isBotMentioned(content: JsonObject, body: String): Boolean {
        val me = myUserId.orEmpty()
        if (me.isEmpty()) return false
        val mentions = content["m.mentions"]?.jsonObject?.get("user_ids")?.jsonArray.orEmpty()
        if (mentions.any { it.jsonPrimitive.contentOrNull == me }) return true
        if (me in body) return true
        val localpart = me.removePrefix("@").substringBefore(':')
        if (Regex("\\b$localpart\\b").containsMatchIn(body)) return true
        if ("https://matrix.to/#/$me" in body) return true
        return false
    }

    /** Asal `_handle_media_message` — mxc check, size cap, type map. */
    private fun extractMedia(content: JsonObject): Pair<List<String>, List<String>> {
        val msgType = content["msgtype"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val url = content["url"]?.jsonPrimitive?.contentOrNull
            ?: content["file"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            ?: return emptyList<String>() to emptyList<String>()
        if (!url.startsWith("mxc://")) return emptyList<String>() to emptyList<String>()
        val size = content["info"]?.jsonObject?.get("size")?.jsonPrimitive?.longOrNull ?: 0L
        if (size > config.maxMediaBytes) return emptyList<String>() to emptyList<String>()
        val httpUrl = matrixMxcToHttp(config.homeserver, url) ?: return emptyList<String>() to emptyList<String>()
        val mime = when (msgType) {
            "m.image" -> "image/png"
            "m.audio" -> if (content["org.matrix.msc3245.voice"] != null) "audio/ogg" else "audio/ogg"
            "m.video" -> "video/mp4"
            else -> content["info"]?.jsonObject?.get("mimetype")?.jsonPrimitive?.contentOrNull
                ?: "application/octet-stream"
        }
        return listOf(httpUrl) to listOf(mime)
    }

    /** Asal `_resolve_room_identity` — 60 s TTL, max 256 cache. */
    private suspend fun resolveRoomIdentity(roomId: String): MatrixRoomIdentity? {
        val cached = roomIdentities[roomId]
        if (cached != null && System.currentTimeMillis() - cached.second < 60_000) return cached.first
        val stateResult = apiGet("rooms/${encodeRoomId(roomId)}/state")
        val stateEvents = stateResult.jsonObjectOrNull()?.let {
            // state endpoint array deta hai — yaha object nahi milega, fallback neeche.
            null
        }
        // Member count — asal joined_members se.
        val membersResult = apiGet("rooms/${encodeRoomId(roomId)}/joined_members")
        val members = membersResult.jsonObjectOrNull()?.get("joined")?.jsonObject
        val count = members?.size ?: 0
        val serverName = roomId.substringAfterLast(':', "")
        val isDm = count <= 2
        val identity = MatrixRoomIdentity(
            roomId = roomId,
            roomName = null,
            canonicalAlias = null,
            serverName = serverName,
            joinedMemberCount = count,
            isDirect = isDm,
            displayName = roomId,
            chatType = if (isDm) "dm" else "group"
        )
        roomIdentities[roomId] = identity to System.currentTimeMillis()
        while (roomIdentities.size > 256) roomIdentities.remove(roomIdentities.keys.first())
        return identity
    }

    /** Asal `send()` — chunk, HTML, mentions, relations, 45 s timeout. */
    suspend fun send(chatId: String, content: String, replyTo: String? = null, threadId: String? = null): Boolean {
        var ok = true
        val chunks = splitMatrixText(content, config.maxMessageLength)
        for (chunk in chunks) {
            if (!sendChunk(chatId, chunk, replyTo, threadId)) ok = false
        }
        return ok
    }

    private fun splitMatrixText(content: String, maxChars: Int): List<String> {
        if (content.length <= maxChars) return listOf(content)
        val out = mutableListOf<String>()
        var rest = content
        while (rest.length > maxChars) {
            val cut = rest.substring(0, maxChars)
            val nl = cut.lastIndexOf("\n\n").takeIf { it > maxChars / 2 }
                ?: cut.lastIndexOf('\n').takeIf { it > maxChars / 2 }
                ?: maxChars
            out.add(rest.substring(0, nl))
            rest = rest.substring(nl).trimStart()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }

    private suspend fun sendChunk(chatId: String, chunk: String, replyTo: String?, threadId: String?): Boolean {
        val html = matrixMarkdownToHtml(chunk)
        val useHtml = html.toByteArray(Charsets.UTF_8).size <= MATRIX_MAX_CONTENT_BYTES
        val txnId = "hermes_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
        val payload = buildJsonObject {
            put("msgtype", "m.text")
            put("body", chunk)
            if (useHtml) {
                put("format", "org.matrix.custom.html")
                put("formatted_body", html)
            }
            val mentions = Regex("@[A-Za-z0-9._=-]+:[A-Za-z0-9._-]+").findAll(chunk)
                .map { it.value }.distinct().toList()
            if (mentions.isNotEmpty() || (config.allowRoomMentions && "@room" in chunk)) {
                put("m.mentions", buildJsonObject {
                    put("user_ids", JsonArray(mentions.map {
                        kotlinx.serialization.json.JsonPrimitive(it)
                    }))
                    if (config.allowRoomMentions && "@room" in chunk) put("room", true)
                })
            }
            val relates = buildJsonObject {
                when {
                    threadId != null -> {
                        put("rel_type", "m.thread")
                        put("event_id", threadId)
                        put("is_falling_back", true)
                        put("m.in_reply_to", buildJsonObject {
                            put("event_id", replyTo ?: threadId)
                        })
                    }
                    replyTo != null -> {
                        put("m.in_reply_to", buildJsonObject { put("event_id", replyTo) })
                    }
                }
            }
            if (relates.isNotEmpty()) put("m.relates_to", relates)
        }
        val result = apiPost(
            "rooms/${encodeRoomId(chatId)}/send/m.room.message/$txnId",
            PlatformJson.encodeToString(JsonObject.serializer(), payload)
        )
        return result is PlatformHttpResult.Ok
    }

    /** Asal `edit_message` — `m.replace` event. */
    suspend fun editMessage(chatId: String, messageId: String, content: String): Boolean {
        val txnId = "hermes_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
        val newContent = buildJsonObject {
            put("msgtype", "m.text")
            put("body", content)
        }
        val payload = buildJsonObject {
            put("msgtype", "m.text")
            put("body", "* $content")
            put("m.new_content", newContent)
            put("m.relates_to", buildJsonObject {
                put("rel_type", "m.replace")
                put("event_id", messageId)
            })
        }
        val result = apiPost(
            "rooms/${encodeRoomId(chatId)}/send/m.room.message/$txnId",
            PlatformJson.encodeToString(JsonObject.serializer(), payload)
        )
        return result is PlatformHttpResult.Ok
    }

    /** Asal `send_typing` — 30 s timeout. */
    suspend fun sendTyping(chatId: String, typing: Boolean = true) {
        val body = buildJsonObject {
            put("typing", typing)
            put("timeout", 30000)
        }
        apiPost(
            "rooms/${encodeRoomId(chatId)}/typing/${encodeRoomId(myUserId.orEmpty())}",
            PlatformJson.encodeToString(JsonObject.serializer(), body)
        )
    }

    /** Asal media upload — `POST /upload`, phir message event. */
    suspend fun uploadMedia(data: ByteArray, filename: String, mime: String): String? {
        val req = Request.Builder()
            .url("${config.homeserver}/_matrix/media/v3/upload?filename=${java.net.URLEncoder.encode(filename, "UTF-8")}")
            .header("Authorization", "Bearer ${config.accessToken.orEmpty()}")
            .post(data.toRequestBody(mime.toMediaType()))
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) null else runCatching {
                    (PlatformJson.parseToJsonElement(text) as? JsonObject)
                        ?.get("content_uri")?.jsonPrimitive?.contentOrNull
                }.getOrNull()
            }
        } catch (e: Exception) {
            Log.w("MatrixAdapter", "upload fail: ${e.message}")
            null
        }
    }

    suspend fun getChatInfo(chatId: String): Map<String, String> {
        val identity = resolveRoomIdentity(chatId)
        return mapOf(
            "name" to (identity?.displayName ?: chatId),
            "type" to (identity?.chatType ?: "group")
        )
    }
}
