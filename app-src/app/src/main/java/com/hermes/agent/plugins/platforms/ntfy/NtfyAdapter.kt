package com.hermes.agent.plugins.platforms.ntfy

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import com.hermes.agent.plugins.platforms.splitTextChunks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import com.hermes.agent.tools.AdapterMediaMethod
import com.hermes.agent.tools.AdapterSendResult
import com.hermes.agent.tools.MessagingAdapter
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID

// ntfy adapter — asal `plugins/platforms/ntfy/adapter.py`
// (`NtfyAdapter`, 377 lines) ka Android roop.
//
// Transport: inbound HTTP streaming GET `{server}/{topic}/json?poll=false`
// (httpx `client.stream`, ek JSON object per line); outbound HTTP POST
// `{server}/{publish_topic}` plain-text body. Koi SDK nahi — OkHttp hi
// kaafi hai. ntfy me koi native identity nahi: topic hi channel hai
// (user_id == topic); `title` publisher-controlled hai, isliye auth
// ke liye kabhi istemal nahi hota.
//
// Android form: streaming GET foreground service ke andar chalta hai;
// publish sirf HTTP POST hai. Token/config sirf user-saved jagah se.

/** Max message length — asal `MAX_MESSAGE_LENGTH = 4096`. */
const val NTFY_MAX_MESSAGE_LENGTH = 4096

/** Dedup window — asal `DEDUP_WINDOW_SECONDS = 300`. */
const val NTFY_DEDUP_WINDOW_SECONDS = 300L

/** Reconnect backoff — asal `RECONNECT_BACKOFF = [2, 5, 10, 30, 60]`. */
val NTFY_RECONNECT_BACKOFF_SECONDS = listOf(2L, 5L, 10L, 30L, 60L)

/** Echo-loop guard tag — asal `X-Tags: hermes-agent`. */
const val NTFY_ECHO_TAG = "hermes-agent"

/** Adapter config — asal `extra` + env wale keys. */
data class NtfyAdapterConfig(
    /** Topic — required (`NTFY_TOPIC`). */
    val topic: String,
    /** Server — default `https://ntfy.sh` (`NTFY_SERVER_URL`). */
    val server: String = "https://ntfy.sh",
    /** Publish topic — default = topic (`NTFY_PUBLISH_TOPIC`). */
    val publishTopic: String? = null,
    /** Token — Keystore/config se (`NTFY_TOKEN`). */
    val token: String? = null,
    /** Markdown header bhejna hai ya nahi (`NTFY_MARKDOWN`, default false). */
    val markdown: Boolean = false,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(topic: String, extra: Map<String, Any?>): NtfyAdapterConfig =
            NtfyAdapterConfig(
                topic = topic,
                server = extraString(extra, "server")?.trimEnd('/') ?: "https://ntfy.sh",
                publishTopic = extraString(extra, "publish_topic"),
                token = extraString(extra, "token"),
                markdown = extraBool(extra, "markdown", false),
                extra = extra
            )
    }
}

/** Inbound ntfy message — asal `_on_message` ka `MessageEvent`. */
data class NtfyInboundEvent(
    val text: String,
    val chatId: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val timestampMillis: Long,
    val raw: JsonObject
)

/** Token se auth header — asal `_build_auth_header`: `:` ho toh Basic, warna Bearer. */
fun ntfyAuthHeader(token: String?): String? {
    val t = token?.trim().orEmpty()
    if (t.isEmpty()) return null
    return if (":" in t) {
        val b64 = java.util.Base64.getEncoder().encodeToString(t.toByteArray(Charsets.UTF_8))
        "Basic $b64"
    } else {
        "Bearer $t"
    }
}

/** Publish headers — asal `_publish_headers` (header order pinned). */
fun ntfyPublishHeaders(token: String?, markdown: Boolean): Map<String, String> {
    val h = LinkedHashMap<String, String>()
    h["Content-Type"] = "text/plain; charset=utf-8"
    h["X-Tags"] = NTFY_ECHO_TAG
    if (markdown) h["X-Markdown"] = "true"
    ntfyAuthHeader(token)?.let { h["Authorization"] = it }
    return h
}

class NtfyAdapter(
    private val config: NtfyAdapterConfig,
    private val onMessage: suspend (NtfyInboundEvent) -> String?,
    httpClient: OkHttpClient? = null
) : MessagingAdapter {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var streamJob: Job? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val dedup = PlatformDedup(maxSize = 1000, ttlSeconds = NTFY_DEDUP_WINDOW_SECONDS)
    private val serverUrl: String get() = config.server.trimEnd('/')

    /**
     * Asal `connect()` — stream loop shuru. Topic khaali ho toh fatal.
     * 401/404 stream par fatal hain (asal `_fatal_status`).
     */
    fun connect(): Boolean {
        if (config.topic.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "ntfy_topic_missing"
            return false
        }
        state = PlatformConnectionState.CONNECTING
        streamJob = scope.launch { runStreamLoop() }
        return true
    }

    fun disconnect() {
        streamJob?.cancel()
        streamJob = null
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal `_run_stream` — backoff ke saath dobara judna. */
    private suspend fun runStreamLoop() {
        var backoffIdx = 0
        var streamStartMillis = 0L
        while (scope.isActive) {
            streamStartMillis = System.currentTimeMillis()
            val fatal = consumeStream()
            if (fatal != null) {
                state = PlatformConnectionState.FATAL
                fatalError = fatal
                return
            }
            if (System.currentTimeMillis() - streamStartMillis >= 60_000) backoffIdx = 0
            val wait = NTFY_RECONNECT_BACKOFF_SECONDS.getOrElse(backoffIdx) { 60L }
            backoffIdx = (backoffIdx + 1).coerceAtMost(NTFY_RECONNECT_BACKOFF_SECONDS.lastIndex)
            delay(wait * 1000)
        }
    }

    /**
     * Asal `_consume_stream` — GET `{server}/{topic}/json?poll=false`,
     * line-by-line JSON. Sirf `event == "message"` dispatch hota hai.
     * Fatal status (401/404) par code wapas deta hai, warna null.
     */
    private suspend fun consumeStream(): String? = withContext(Dispatchers.IO) {
        val url = "$serverUrl/${config.topic}/json?poll=false"
        val reqBuilder = Request.Builder().url(url).get()
        ntfyAuthHeader(config.token)?.let { reqBuilder.header("Authorization", it) }
        try {
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401) return@withContext "ntfy_unauthorized"
                if (resp.code == 404) return@withContext "ntfy_topic_not_found"
                if (!resp.isSuccessful) return@withContext null
                state = PlatformConnectionState.CONNECTED
                val source = resp.body?.source() ?: return@withContext null
                val buffer = okio.Buffer()
                while (scope.isActive) {
                    val line = try {
                        source.readUtf8Line() ?: break
                    } catch (e: Exception) {
                        break
                    }
                    if (line.isBlank()) continue
                    val obj = runCatching {
                        PlatformJson.parseToJsonElement(line) as? JsonObject
                    }.getOrNull() ?: continue
                    if (obj["event"]?.jsonPrimitive?.contentOrNull != "message") continue
                    handleStreamEvent(obj)
                }
                null
            }
        } catch (e: Exception) {
            Log.w("NtfyAdapter", "stream fail: ${e.message}")
            null
        }
    }

    /** Asal `_on_message` — echo tag, khaali body, dedup. */
    private suspend fun handleStreamEvent(event: JsonObject) {
        val tags = event["tags"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (NTFY_ECHO_TAG in tags) return
        val text = event["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (text.isEmpty()) return
        val id = event["id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString().replace("-", "")
        if (!dedup.remember(id)) return
        val topic = event["topic"]?.jsonPrimitive?.contentOrNull ?: config.topic
        val timeSec = event["time"]?.jsonPrimitive?.longOrNull
        val ev = NtfyInboundEvent(
            text = text,
            chatId = topic,
            userId = topic,
            userName = topic,
            messageId = id,
            timestampMillis = (timeSec ?: (System.currentTimeMillis() / 1000)) * 1000,
            raw = event
        )
        val reply = onMessage(ev)
        if (!reply.isNullOrEmpty()) publish(topic, reply)
    }

    /**
     * Asal `send()` ka andar wala publish — POST publish topic par
     * plain text. Naam `publish` isliye hai taaki MessagingAdapter ke
     * `send(chatId, content, metadata)` override se takraav na ho
     * (do-arg wali call dono par jaa sakti thi — overload ambiguity).
     * `publishTopic` se topic badla ja sakta hai.
     */
    suspend fun publish(chatId: String, content: String, publishTopic: String? = null): Boolean {
        val topic = publishTopic ?: config.publishTopic ?: chatId
        val body = content.take(NTFY_MAX_MESSAGE_LENGTH)
        val url = "$serverUrl/$topic"
        val result = platformPostJson(
            http, url, body,
            headers = ntfyPublishHeaders(config.token, config.markdown)
        )
        return when (result) {
            is PlatformHttpResult.Ok -> true
            is PlatformHttpResult.Error -> {
                Log.w("NtfyAdapter", "publish fail ${result.status}: ${result.message}")
                false
            }
        }
    }

    /** Asal `send` ka chunked roop — 4096 se bada text kaat kar bhejta hai. */
    suspend fun sendChunked(chatId: String, content: String): Boolean {
        var ok = true
        for (chunk in splitTextChunks(content, NTFY_MAX_MESSAGE_LENGTH)) {
            if (!publish(chatId, chunk)) ok = false
        }
        return ok
    }

    fun getChatInfo(chatId: String): Map<String, String> =
        mapOf("name" to chatId, "type" to "dm")

    // --- MessagingAdapter implementation ---

    override suspend fun send(chatId: String, content: String, metadata: Map<String, Any?>?): AdapterSendResult {
        val publishTopic = metadata?.get("publish_topic") as? String
        val success = publish(chatId, content, publishTopic)
        if (success) {
            return AdapterSendResult(true)
        } else {
            return AdapterSendResult(false, error = "Failed to publish to ntfy topic")
        }
    }

    override fun supportsMedia(method: AdapterMediaMethod): Boolean = false

    override suspend fun sendImageFile(chatId: String, imagePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?): AdapterSendResult =
        AdapterSendResult(false, error = "ntfy does not support native image delivery")

    override suspend fun sendVideo(chatId: String, videoPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?): AdapterSendResult =
        AdapterSendResult(false, error = "ntfy does not support native video delivery")

    override suspend fun sendVoice(chatId: String, audioPath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?): AdapterSendResult =
        AdapterSendResult(false, error = "ntfy does not support native voice delivery")

    override suspend fun sendDocument(chatId: String, filePath: String, caption: String?, replyTo: String?, metadata: Map<String, Any?>?): AdapterSendResult =
        AdapterSendResult(false, error = "ntfy does not support native document delivery")

    override suspend fun addReaction(chatId: String, messageId: String?, emoji: String): AdapterSendResult =
        AdapterSendResult(false, error = "ntfy does not support message reactions")

    override suspend fun removeReaction(chatId: String, messageId: String?): AdapterSendResult =
        AdapterSendResult(false, error = "ntfy does not support message reactions")
}
