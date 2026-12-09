package com.hermes.agent.gateway.platforms.yuanbao

import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.tools.YuanbaoAdapter as ToolsYuanbaoAdapter
import com.hermes.agent.tools.YuanbaoSendResult as ToolsYuanbaoSendResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

// Yuanbao adapter — asal `gateway/platforms/yuanbao.py` ka `YuanbaoAdapter`
// (2820 lines) ka Android roop.
//
// Transport: persistent WebSocket (`wss://bot-wss.yuanbao.tencent.com/wss/connection`),
// sign-token (app_id/app_secret) → AUTH_BIND → ping/pong heartbeat (30s) →
// reconnect (backoff, max 100). Login me koi QR/scan nahi — credentials
// Tencent Yuanbao bot platform se `app_id` + `app_secret` hain (user-saved
// config/Keystore se; kabhi code me nahi).
//
// Inbound: WS push (protobuf ya JSON) → 1.5s debounce → 20-stage pipeline
// (asal `InboundPipelineBuilder` order) → normalized `YuanbaoInboundEvent`
// → `onMessage` (agent). Outbound: WS business request (C2C/group encode),
// text chunking (4000 chars, fence-aware), per-chat lock, 3x retry,
// RUNNING/FINISH reply heartbeat, 120s slow-response notice.
//
// HermesApp wiring pending hai: adapter banakar `connect()` bulana,
// `onMessage` ko agent turn se jodna, `transcriptStore` + `pairingStore`
// dena, aur `YuanbaoAdapterHolder` (tools) me register karna —
// `HermesApp.kt` ko chhoona is task me mana hai, isliye yeh pending list me hai.

/** Max text chunk — asal `YuanbaoAdapter.MAX_TEXT_CHUNK` (4000). */
const val YUANBAO_MAX_TEXT_CHUNK = 4000

/** DM text cap — asal `YuanbaoAdapter.DM_MAX_CHARS` (10000). */
const val YUANBAO_DM_MAX_CHARS = 10000

/** Media max size — asal `YuanbaoAdapter.MEDIA_MAX_SIZE_MB` (50 MB). */
const val YUANBAO_MEDIA_MAX_SIZE_MB = 50

/** Dedup TTL — asal `MessageDeduplicator(ttl_seconds=300)`. */
const val YUANBAO_DEDUP_TTL_SECONDS = 300L

/** Member cache TTL — asal `MEMBER_CACHE_TTL_S` (300s). */
const val YUANBAO_MEMBER_CACHE_TTL_SECONDS = 300L

/** Reply heartbeat interval — asal `REPLY_HEARTBEAT_INTERVAL_S` (2s). */
const val YUANBAO_REPLY_HEARTBEAT_INTERVAL_MS = 2000L

/** Reply heartbeat auto-FINISH — asal `REPLY_HEARTBEAT_TIMEOUT_S` (30s). */
const val YUANBAO_REPLY_HEARTBEAT_TIMEOUT_MS = 30_000L

/** Slow-response timeout — asal `SLOW_RESPONSE_TIMEOUT_S` (120s). */
const val YUANBAO_SLOW_RESPONSE_TIMEOUT_MS = 120_000L

/** Observed-media backfill lookback — asal `OBSERVED_MEDIA_BACKFILL_LOOKBACK` (50). */
const val YUANBAO_OBSERVED_MEDIA_LOOKBACK = 50

/** Observed-media per-turn cap — asal `OBSERVED_MEDIA_BACKFILL_MAX_RESOLVE_PER_TURN` (12). */
const val YUANBAO_OBSERVED_MEDIA_MAX_PER_TURN = 12

/** Resource cache TTL — asal `MediaResolveMiddleware._RESOURCE_CACHE_TTL_S` (24h). */
const val YUANBAO_RESOURCE_CACHE_TTL_MS = 24L * 60 * 60 * 1000

/** Resource cache max size — asal `_RESOURCE_CACHE_MAX_SIZE` (256). */
const val YUANBAO_RESOURCE_CACHE_MAX_SIZE = 256

/** Msg content cache cap — asal 200 entries. */
const val YUANBAO_MSG_CONTENT_CACHE_MAX = 200

private val LOG: Logger = Logger.getLogger("YuanbaoAdapter")

/**
 * Yuanbao adapter.
 *
 * @param config app_id/app_secret (Keystore se), ws_url, api_domain, policies.
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation(sessionId, text)` se jodta hai).
 *   Null matlab jawab nahi (observed-only message).
 * @param transcriptStore recall/observe/quote/observed-media seam —
 *   null ho toh woh steps degrade hokar skip hote hain (NOT DONE list dekho).
 * @param isPairingApproved pairing-approved sender hai ya nahi
 *   (`PairingStore.isApproved("yuanbao", sender)` — HermesApp deta hai).
 * @param onHomeChannelDesignated auto-sethome ne home channel chuna —
 *   HermesApp isse config.yaml + env me persist karega.
 * @param gateEnv scope-aware env reader (allow-all opt-in ke liye);
 *   default khaali = fail-closed.
 * @param httpClient custom OkHttp (null = default).
 */
class YuanbaoAdapter(
    private val config: YuanbaoAdapterConfig,
    private val onMessage: suspend (YuanbaoInboundEvent) -> String?,
    private val transcriptStore: YuanbaoTranscriptStore? = null,
    private val isPairingApproved: (String) -> Boolean = { false },
    private val onHomeChannelDesignated: ((chatId: String, chatName: String) -> Unit)? = null,
    gateEnv: (String) -> String = { "" },
    httpClient: OkHttpClient? = null
) : ToolsYuanbaoAdapter {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val signManager = YuanbaoSignManager(http = http)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set
    @Volatile var botId: String? = config.botId
        private set

    private val accessPolicy = YuanbaoAccessPolicy(
        dmPolicy = config.dmPolicy,
        dmAllowFrom = config.dmAllowFrom,
        groupPolicy = config.groupPolicy,
        groupAllowFrom = config.groupAllowFrom,
        gateEnv = gateEnv
    )

    private val connection = YuanbaoConnection(
        config = config,
        signManager = signManager,
        onInboundPush = { frame -> scope.launch { runPipeline(listOf(frame)) } },
        onStateChange = { s -> state = s },
        getBotId = { botId },
        setBotId = { botId = it },
        http = http
    )

    /** WS reconnect / network jitter dedup — asal `MessageDeduplicator(ttl_seconds=300)`. */
    private val dedup = PlatformDedup(maxSize = 1000, ttlSeconds = YUANBAO_DEDUP_TTL_SECONDS)

    /** group_code -> (updated_ms, members) — @mention resolution ke liye. */
    private val memberCache = ConcurrentHashMap<String, Pair<Long, List<YuanbaoGroupMember>>>()

    /** msg_id -> content (bounded 200) — recall content-match + quote local media. */
    private val msgContentCache = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > YUANBAO_MSG_CONTENT_CACHE_MAX
    }

    /** session_key -> msg_id/text, jo abhi process ho raha hai (recall interrupt ke liye). */
    private val processingMsgIds = ConcurrentHashMap<String, String>()
    private val processingMsgTexts = ConcurrentHashMap<String, String>()

    /** Per-chat send lock — asal `MessageSender._chat_locks` (LRU cap 1000). */
    private val chatLocks = object : LinkedHashMap<String, Mutex>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Mutex>?): Boolean =
            size > 1000
    }

    /** Per-session group dispatch lock — asal group queue (serial per session). */
    private val groupDispatchLocks = ConcurrentHashMap<String, Mutex>()

    /** Resource download cache — asal `MediaResolveMiddleware._resource_cache`. */
    private val resourceCache = ConcurrentHashMap<String, Triple<String, String, Long>>()

    /** Reply heartbeat tasks — asal `HeartbeatManager._reply_heartbeat_tasks`. */
    private val replyHeartbeatJobs = ConcurrentHashMap<String, Job>()
    private val replyHeartbeatLastActive = ConcurrentHashMap<String, Long>()

    /** Slow-response notifier tasks — asal `SlowResponseNotifier._tasks`. */
    private val slowNotifierJobs = ConcurrentHashMap<String, Job>()

    private var autoSethomeDone: Boolean =
        !config.homeChannel.isNullOrEmpty() && !config.homeChannel.startsWith("group:")

    private fun chatLock(chatId: String): Mutex = synchronized(chatLocks) {
        chatLocks.getOrPut(chatId) { Mutex() }
    }

    private fun setFatal(code: String, message: String, retryable: Boolean) {
        fatalError = "$code: $message"
        if (!retryable) state = PlatformConnectionState.FATAL
        LOG.severe("Yuanbao fatal [$code]: $message")
    }

    // -- Connection -------------------------------------------------------

    /** Asal `connect()` — WS open + AUTH_BIND. */
    suspend fun connect(): Boolean {
        state = PlatformConnectionState.CONNECTING
        if (config.appId.isBlank() || config.appSecret.isBlank()) {
            setFatal("yuanbao_missing_credentials", "YUANBAO_APP_ID and YUANBAO_APP_SECRET are required", retryable = false)
            return false
        }
        return connection.open()
    }

    /** Asal `disconnect()` — loops band, WS band, heartbeat/notifier band. */
    suspend fun disconnect() {
        connection.close()
        for ((_, job) in replyHeartbeatJobs) job.cancel()
        replyHeartbeatJobs.clear()
        replyHeartbeatLastActive.clear()
        for ((_, job) in slowNotifierJobs) job.cancel()
        slowNotifierJobs.clear()
        state = PlatformConnectionState.DISCONNECTED
        LOG.info("Yuanbao disconnected")
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        scope.launch { disconnect() }
    }

    /** Cached sign-token — asal `_get_cached_token`. */
    suspend fun getCachedToken(): YuanbaoSignToken =
        signManager.getToken(config.appId, config.appSecret, config.apiDomain, config.routeEnv)

    // -- Inbound pipeline ---------------------------------------------------
    // Asal `InboundPipelineBuilder` order (20 stages). Har stage yaha ek
    // private function hai; STOP milte hi pipeline ruk jati hai.

    /** WS se aaye frames (debounce ke baad) pipeline me chalao. */
    suspend fun runPipeline(rawFrames: List<ByteArray>) {
        val ctx = YuanbaoInboundContext(rawFrames)
        // 1. decode
        val merged = decodeFrames(ctx) ?: return
        ctx.push = merged.first
        ctx.decodedVia = merged.second
        val push = ctx.push ?: return
        // 2. extract-fields
        ctx.fromAccount = push.fromAccount
        ctx.groupCode = push.groupCode
        ctx.groupName = push.groupName
        ctx.senderNickname = push.senderNickname
        ctx.msgBody = push.msgBody
        ctx.msgId = push.msgId
        ctx.cloudCustomData = push.cloudCustomData
        // 3. recall_guard (terminal — recall kabhi dispatch nahi hota)
        if (push.callbackCommand in YUANBAO_RECALL_COMMANDS) {
            ctx.isRecall = true
            handleRecall(ctx)
            return
        }
        // 4. dedup
        if (ctx.msgId.isNotEmpty() && !dedup.remember(ctx.msgId)) {
            LOG.fine("Yuanbao duplicate message ignored: msg_id=${ctx.msgId}")
            return
        }
        // 5. skip-self
        if (ctx.fromAccount.isNotEmpty() && ctx.fromAccount == botId) return
        // 6. chat-routing
        if (ctx.groupCode.isNotEmpty()) {
            ctx.chatId = "group:${ctx.groupCode}"
            ctx.chatType = "group"
            ctx.chatName = ctx.groupName.ifEmpty { ctx.groupCode }
        } else {
            ctx.chatId = "direct:${ctx.fromAccount}"
            ctx.chatType = "dm"
            ctx.chatName = ctx.senderNickname.ifEmpty { ctx.fromAccount }
        }
        // 7. access-guard
        if (ctx.chatType == "dm" && !accessPolicy.isDmIntakeAllowed(ctx.fromAccount)) return
        if (ctx.chatType == "group" && !accessPolicy.isGroupAllowed(ctx.groupCode)) return
        // 8. extract-content
        ctx.rawText = yuanbaoRewriteSlashCommand(yuanbaoExtractText(ctx.msgBody))
        ctx.mediaRefs = yuanbaoExtractInboundMediaRefs(ctx.msgBody).toMutableList()
        ctx.forwardedRecords = yuanbaoExtractForwardedRecords(ctx.msgBody)
        // 9. placeholder-filter (media resolve ke baad dobara check hota hai)
        if (yuanbaoIsSkippablePlaceholder(ctx.rawText, ctx.mediaRefs.size)) return
        // 10. owner-command
        val (matchedCmd, cmdLine, isOwner) = yuanbaoDetectOwnerCommand(push, ctx.msgBody, ctx.chatType, ctx.fromAccount)
        if (matchedCmd != null && !isOwner) {
            LOG.info("Yuanbao reject non-owner slash command: chat=${ctx.chatId} from=${ctx.fromAccount} cmd=$matchedCmd")
            scope.launch { send(ctx.chatId, yuanbaoOwnerCommandDeniedText(matchedCmd)) }
            return
        }
        if (matchedCmd != null && isOwner && cmdLine != null) {
            ctx.ownerCommand = matchedCmd
            ctx.rawText = cmdLine
        }
        // 11. build-source
        ctx.source = yuanbaoBuildSource(
            chatId = ctx.chatId, chatType = ctx.chatType, chatName = ctx.chatName,
            userId = ctx.fromAccount.ifEmpty { null },
            userName = ctx.senderNickname.ifEmpty { ctx.fromAccount },
            threadId = if (ctx.chatType == "group") "main" else null,
            messageId = ctx.msgId
        )
        // 12. group-at-guard — bina @bot ke group message sirf observe hota hai
        if (ctx.chatType == "group" && ctx.ownerCommand == null && !yuanbaoIsAtBot(ctx.msgBody, botId)) {
            observeGroupMessage(ctx)
            ctx.observedOnly = true
            return
        }
        // 13. auto-sethome
        maybeAutoSethome(ctx)
        // 14. group-attribution
        if (ctx.chatType == "group" && ctx.ownerCommand == null) {
            ctx.channelPrompt = yuanbaoBuildGroupChannelPrompt(ctx.msgBody, botId)
            ctx.rawText = "[${ctx.senderNickname.ifEmpty { ctx.fromAccount }.ifEmpty { "unknown" }}|${ctx.fromAccount.ifEmpty { "unknown" }}]\n${ctx.rawText}"
            ctx.source = ctx.source?.copy(userName = null)
        }
        // 15. classify-msg-type
        ctx.msgType = yuanbaoClassifyMessageType(ctx.rawText, ctx.msgBody)
        // 16. quote-context
        val (quoteId, quoteText) = yuanbaoExtractQuoteContext(ctx.cloudCustomData)
        ctx.replyToMessageId = quoteId
        ctx.replyToText = quoteText
        ctx.quoteMediaRefs = extractQuoteMediaRefs(ctx)
        // 17. forwarded-records-parse
        if (ctx.forwardedRecords != null) {
            try {
                sendHeartbeatOnce(ctx.chatId, YUANBAO_HEARTBEAT_RUNNING)
                val refs = mutableListOf<YuanbaoMediaRef>()
                ctx.rawText = yuanbaoBuildForwardText(
                    ctx.forwardedRecords!!, ctx.senderNickname, ctx.rawText,
                    isDispatch = true, collectRefs = refs
                )
                ctx.mediaRefs.addAll(refs)
            } catch (e: Exception) {
                LOG.warning("Yuanbao forwarded-records deep parse failed: ${e.message}")
            }
        }
        // 18. media-resolve
        resolveMedia(ctx)
        // placeholder dobara check — sirf apni media ginni jati hai
        if (yuanbaoIsSkippablePlaceholder(ctx.rawText, countOwnMedia(ctx))) return
        // 19. patch-anchors
        ctx.rawText = yuanbaoPatchAnchors(ctx.rawText, ctx.mediaUrls, ctx.mediaTypes)
        // 20. dispatch
        dispatch(ctx)
    }

    /** Frames decode karo + merge — asal `DecodeMiddleware.handle`. */
    private fun decodeFrames(ctx: YuanbaoInboundContext): Pair<YuanbaoInboundPush, String>? {
        var merged: YuanbaoInboundPush? = null
        var via = ""
        for (data in ctx.rawFrames) {
            val (push, decodedVia) = decodeSingleFrame(data)
            if (push == null) {
                LOG.info("Yuanbao push decoded but no valid message. raw hex(first64)=${data.take(64).joinToString("") { "%02x".format(it) }}")
            } else if (merged == null) {
                merged = push
                via = decodedVia
            } else if (push.msgBody.isNotEmpty()) {
                merged = merged.copy(
                    msgBody = merged.msgBody + listOf(YuanbaoMsgBodyElement.text("\n")) + push.msgBody
                )
            }
        }
        if (merged == null) return null
        return merged to via
    }

    /** Ek frame → (push, "json"|"protobuf") — asal `DecodeMiddleware._decode_single`. */
    private fun decodeSingleFrame(data: ByteArray): Pair<YuanbaoInboundPush?, String> {
        val jsonPush = try {
            val parsed = PlatformJson.parseToJsonElement(String(data, Charsets.UTF_8))
            if (parsed is JsonObject) yuanbaoParseJsonPush(parsed) else null
        } catch (e: Exception) {
            null
        }
        if (jsonPush != null) return jsonPush to "json"
        val protoPush = try {
            yuanbaoDecodeInboundPush(data)
        } catch (e: Exception) {
            null
        }
        if (protoPush != null) return protoPush to "protobuf"
        return null to ""
    }

    /** Group message observe karo — asal `GroupAtGuardMiddleware._observe_group_message`. */
    private fun observeGroupMessage(ctx: YuanbaoInboundContext) {
        val store = transcriptStore ?: return
        val source = ctx.source ?: return
        try {
            val sessionId = store.getOrCreateSessionId(source)
            var bodyText = ctx.rawText
            if (ctx.forwardedRecords != null) {
                val summary = yuanbaoBuildForwardText(
                    ctx.forwardedRecords!!, ctx.senderNickname, "",
                    isDispatch = false
                )
                if (summary.isNotEmpty()) bodyText = if (bodyText.isNotEmpty()) "$bodyText\n$summary" else summary
            }
            val senderDisplay = ctx.senderNickname.ifEmpty { ctx.fromAccount }
            val entry = mutableMapOf<String, Any?>(
                "role" to "user",
                "content" to "[$senderDisplay|${source.userId ?: "unknown"}]\n$bodyText",
                "timestamp" to java.time.Instant.now().toString(),
                "observed" to true
            )
            if (ctx.msgId.isNotEmpty()) entry["message_id"] = ctx.msgId
            store.appendToTranscript(sessionId, entry)
        } catch (e: Exception) {
            LOG.warning("Yuanbao failed to observe group message: ${e.message}")
        }
    }

    /** Auto-sethome — asal `AutoSetHomeMiddleware` (persist HermesApp karta hai). */
    private fun maybeAutoSethome(ctx: YuanbaoInboundContext) {
        if (autoSethomeDone) return
        if (!senderMayDesignateHome(ctx)) return
        val currentHome = config.homeChannel.orEmpty()
        val shouldSet = currentHome.isEmpty() ||
            (currentHome.startsWith("group:") && ctx.chatType == "dm")
        if (ctx.chatType == "dm") autoSethomeDone = true
        if (shouldSet) {
            onHomeChannelDesignated?.invoke(ctx.chatId, ctx.chatName.ifEmpty { "Home" })
            LOG.info("Yuanbao auto-sethome: designated ${ctx.chatId} (${ctx.chatName}) as home channel")
        }
    }

    /** Sender home designate kar sakta hai ya nahi — asal `_sender_may_designate_home`. */
    private fun senderMayDesignateHome(ctx: YuanbaoInboundContext): Boolean {
        val sender = ctx.fromAccount.trim()
        if (sender.isEmpty()) return false
        if (ctx.chatType == "dm") {
            if (accessPolicy.isDmAllowed(sender)) return true
            if (accessPolicy.dmPolicy == "pairing") return isPairingApproved(sender)
            return false
        }
        val groupCode = ctx.groupCode.trim()
        if (ctx.chatType != "group" || groupCode.isEmpty()) return false
        if (accessPolicy.groupPolicy == "allowlist") return accessPolicy.isGroupAllowed(groupCode)
        return accessPolicy.groupPolicy == "open" && accessPolicy.isOpenDmOptedIn()
    }

    /** Quote wale message ke ybres refs — asal `QuoteContextMiddleware` transcript lookup. */
    private fun extractQuoteMediaRefs(ctx: YuanbaoInboundContext): List<YuanbaoYbresRef> {
        val replyId = ctx.replyToMessageId ?: return emptyList()
        val store = transcriptStore ?: return emptyList()
        val source = ctx.source ?: return emptyList()
        return try {
            val sessionId = store.getOrCreateSessionId(source)
            val history = store.loadTranscript(sessionId)
            for (msg in history.asReversed()) {
                val mid = msg["message_id"]?.toString().orEmpty()
                if (mid.isEmpty() || mid != replyId) continue
                val content = msg["content"]?.toString().orEmpty()
                if ("|ybres:" in content) return yuanbaoIterYbresRefs(content)
                break
            }
            emptyList()
        } catch (e: Exception) {
            LOG.warning("Yuanbao quote transcript lookup failed: ${e.message}")
            emptyList()
        }
    }

    /** Apni media ki ginati — placeholder re-check ke liye (asal `own_count`). */
    private fun countOwnMedia(ctx: YuanbaoInboundContext): Int {
        // MediaResolve ke baad mediaUrls me apni + quoted/observed mili hoti
        // hain; asal `own_count` sirf is message ki media ginta hai. Yaha
        // mediaRefs (is message ke) se ginna sahi hai — resolve fail hone
        // par bhi placeholder skip hota hai (asal se halka farq, safe side).
        return ctx.mediaRefs.size
    }

    // -- Media resolve ------------------------------------------------------
    // Asal `MediaResolveMiddleware`: apni media → quoted media → group me
    // observed-media backfill. Har rid/resourceId pehle in-memory cache,
    // phir `/api/resource/v1/download` se real URL, phir download + local cache.

    private fun getCachedResource(resourceId: String): Pair<String, String>? {
        if (resourceId.isEmpty()) return null
        val entry = resourceCache[resourceId] ?: return null
        val (path, mime, ts) = entry
        if (System.currentTimeMillis() - ts > YUANBAO_RESOURCE_CACHE_TTL_MS || !File(path).exists()) {
            resourceCache.remove(resourceId)
            return null
        }
        return path to mime
    }

    private fun putCachedResource(resourceId: String, localPath: String, mime: String) {
        if (resourceId.isEmpty()) return
        if (resourceCache.size >= YUANBAO_RESOURCE_CACHE_MAX_SIZE) {
            val oldest = resourceCache.entries.sortedBy { it.value.third }
                .take(YUANBAO_RESOURCE_CACHE_MAX_SIZE / 4)
            for (e in oldest) resourceCache.remove(e.key)
        }
        resourceCache[resourceId] = Triple(localPath, mime, System.currentTimeMillis())
    }

    /** resourceId → direct download URL — asal `_fetch_resource_url` (401 par ek retry). */
    private suspend fun fetchResourceUrl(resourceId: String): String {
        val rid = resourceId.trim()
        if (rid.isEmpty()) throw RuntimeException("missing resource_id")
        fun authHeaders(tokenData: YuanbaoSignToken, fallbackSource: String): Map<String, String>? {
            val token = tokenData.token.trim()
            val bot = tokenData.botId.trim().ifEmpty { botId.orEmpty() }.ifEmpty { config.appId }.trim()
            if (token.isEmpty() || bot.isEmpty()) return null
            val source = tokenData.source.trim().ifEmpty { fallbackSource }.ifEmpty { "web" }
            return mapOf(
                "Content-Type" to "application/json",
                "X-ID" to bot,
                "X-Token" to token,
                "X-Source" to source
            )
        }
        var headers = authHeaders(getCachedToken(), "web")
            ?: throw RuntimeException("missing token or bot_id for resource download")
        val apiUrl = "${config.apiDomain}/api/resource/v1/download"
        for (attempt in 0 until 2) {
            val url = "$apiUrl?resourceId=${java.net.URLEncoder.encode(rid, "UTF-8")}"
            val result = platformGet(http, url, headers)
            val ok = result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Ok
            if (ok == null) {
                val err = result as? com.hermes.agent.plugins.platforms.PlatformHttpResult.Error
                if (err?.status == 401 && attempt == 0) {
                    val refreshed = signManager.forceRefresh(config.appId, config.appSecret, config.apiDomain, config.routeEnv)
                    headers = authHeaders(refreshed, headers["X-Source"].orEmpty()) ?: break
                    continue
                }
                throw RuntimeException("resource/v1/download HTTP ${err?.status ?: 0}")
            }
            val payload = PlatformJson.parseToJsonElement(ok.body) as? JsonObject
                ?: throw RuntimeException("resource/v1/download parse error")
            val code = payload["code"]?.jsonPrimitive?.longOrNull
            if (code != null && code != 0L) {
                throw RuntimeException("resource/v1/download failed: code=$code, msg=${payload["msg"]?.jsonPrimitive?.contentOrNull.orEmpty()}")
            }
            val data = (payload["data"] as? JsonObject) ?: payload
            val realUrl = (data["url"] ?: data["realUrl"])?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (realUrl.isNotEmpty()) return realUrl
            throw RuntimeException("resource/v1/download missing url/realUrl")
        }
        throw RuntimeException("resource/v1/download did not return a URL")
    }

    /** Placeholder resource URL ko fetchable URL me badlo — asal `_resolve_download_url`. */
    private suspend fun resolveDownloadUrl(url: String): String {
        val rid = yuanbaoParseResourceId(url)
        if (rid.isEmpty()) return url
        return try {
            fetchResourceUrl(rid)
        } catch (e: Exception) {
            url
        }
    }

    /** Download + local cache — asal `_download_and_cache`. */
    private suspend fun downloadAndCache(
        fetchUrl: String, kind: String, fileName: String?, logTag: String, resourceId: String
    ): Pair<String, String>? {
        if (resourceId.isNotEmpty()) {
            getCachedResource(resourceId)?.let { return it }
        }
        val cacheDir = config.mediaCacheDir
        if (cacheDir == null) {
            LOG.warning("Yuanbao inbound media download skipped: no mediaCacheDir ($logTag)")
            return null
        }
        val (fileBytes, contentType) = try {
            yuanbaoDownloadUrl(fetchUrl, maxSizeMb = YUANBAO_MEDIA_MAX_SIZE_MB, http = http)
        } catch (e: Exception) {
            LOG.warning("Yuanbao inbound media download failed: kind=$kind $logTag err=${e.message}")
            return null
        }
        val dest: File
        val mime: String
        when (kind) {
            "image" -> {
                val ext = guessImageExtFromUrl(fetchUrl)
                dest = File(cacheDir, "yb_${resourceId.ifEmpty { yuanbaoMd5Hex(fileBytes).take(16) }}$ext")
                mime = yuanbaoGuessMimeType("image$ext").let {
                    if (it.startsWith("image/")) it
                    else if (contentType.startsWith("image/")) contentType else "image/jpeg"
                }
            }
            "video" -> {
                dest = File(cacheDir, "yb_${resourceId.ifEmpty { yuanbaoMd5Hex(fileBytes).take(16) }}.mp4")
                mime = yuanbaoGuessMimeType(dest.name).ifEmpty { contentType }.ifEmpty { "video/mp4" }
            }
            else -> {
                val name = fileName?.ifEmpty { null }
                    ?: fetchUrl.substringAfterLast('/').substringBefore('?').ifEmpty { "file" }
                dest = File(cacheDir, "yb_${resourceId.ifEmpty { yuanbaoMd5Hex(fileBytes).take(16) }}_${sanitizeFileName(name)}")
                mime = yuanbaoGuessMimeType(name).ifEmpty { contentType }.ifEmpty { "application/octet-stream" }
            }
        }
        try {
            cacheDir.mkdirs()
            dest.writeBytes(fileBytes)
        } catch (e: Exception) {
            LOG.warning("Yuanbao inbound media cache failed: $logTag err=${e.message}")
            return null
        }
        putCachedResource(resourceId, dest.absolutePath, mime)
        return dest.absolutePath to mime
    }

    private fun guessImageExtFromUrl(url: String): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        val dotExt = if (ext.isEmpty()) "" else ".$ext"
        return if (dotExt in setOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic", ".tiff")) dotExt else ".jpg"
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "file" }

    /** Media refs resolve karo — asal `_resolve_media_urls` / `_resolve_ybres_refs`. */
    private suspend fun resolveMedia(ctx: YuanbaoInboundContext) {
        val urls = mutableListOf<String>()
        val types = mutableListOf<String>()
        fun addUnique(pairs: List<Pair<String, String>>) {
            for ((u, m) in pairs) {
                if (u.isNotEmpty() && u !in urls) {
                    urls.add(u)
                    types.add(m)
                }
            }
        }
        // 1) Is message ki media
        addUnique(resolveMediaRefs(ctx.mediaRefs))
        // 2) Quoted media pehle; warna group me observed-media backfill
        if (ctx.replyToMessageId != null) {
            if (ctx.quoteMediaRefs.isNotEmpty()) {
                addUnique(resolveYbresRefs(ctx.quoteMediaRefs, "quote"))
            } else {
                addUnique(collectQuoteLocalMedia(ctx))
            }
        } else if (ctx.chatType == "group") {
            try {
                addUnique(collectObservedMedia(ctx.source))
            } catch (e: Exception) {
                LOG.warning("Yuanbao observed-image hydration raised, continuing anyway: ${e.message}")
            }
        }
        ctx.mediaUrls = urls
        ctx.mediaTypes = types
    }

    private suspend fun resolveMediaRefs(refs: List<YuanbaoMediaRef>): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val active = mutableListOf<Tuple4<String, String, String, String>>()
        for (ref in refs) {
            val kind = ref.kind.trim().lowercase()
            val url = ref.url.trim()
            if (kind !in YUANBAO_RESOLVABLE_MEDIA_KINDS || url.isEmpty()) continue
            val rid = yuanbaoParseResourceId(url)
            if (rid.isNotEmpty()) {
                val hit = getCachedResource(rid)
                if (hit != null) {
                    out.add(hit)
                    continue
                }
            }
            active.add(Tuple4(kind, ref.name.trim(), rid, url))
        }
        // Cache-hit wale `out` me pehle se hain; active ko bounded concurrency se resolve karo.
        val resolved = resolveBatch(active, getUrl = { resolveDownloadUrl(it) }, logPrefix = "media")
        // Input order barkaraar: cache hits pehle, phir resolved (asal order-preserving gather jaisa).
        out.addAll(resolved)
        return out
    }

    private suspend fun resolveYbresRefs(refs: List<YuanbaoYbresRef>, logPrefix: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val active = mutableListOf<Tuple4<String, String, String, String>>()
        for ((rid, kind, filename) in refs) {
            if (kind !in YUANBAO_RESOLVABLE_MEDIA_KINDS) continue
            val hit = getCachedResource(rid)
            if (hit != null) out.add(hit) else active.add(Tuple4(kind, filename, rid, rid))
        }
        out.addAll(resolveBatch(active, getUrl = { fetchResourceUrl(it) }, logPrefix = logPrefix))
        return out
    }

    /** Bounded-concurrency resolve — asal `_gather_resolve` (order barkaraar, per-item fail isolated). */
    private suspend fun resolveBatch(
        active: List<Tuple4<String, String, String, String>>,
        getUrl: suspend (String) -> String,
        logPrefix: String
    ): List<Pair<String, String>> {
        if (active.isEmpty()) return emptyList()
        val semaphore = Semaphore(config.mediaResolveConcurrency)
        val results = arrayOfNulls<Pair<String, String>?>(active.size)
        val jobs = active.mapIndexed { idx, item ->
            scope.launch {
                semaphore.acquire()
                try {
                    val fetchUrl = try {
                        getUrl(item.fourth)
                    } catch (e: Exception) {
                        LOG.warning("Yuanbao $logPrefix resolve failed: rid=${item.fourth} kind=${item.first} err=${e.message}")
                        return@launch
                    }
                    results[idx] = downloadAndCache(
                        fetchUrl = fetchUrl, kind = item.first, fileName = item.second.ifEmpty { null },
                        logTag = "$logPrefix rid=${item.third}", resourceId = item.third
                    )
                } finally {
                    semaphore.release()
                }
            }
        }
        jobs.forEach { it.join() }
        return results.filterNotNull()
    }

    /** Observed media backfill — asal `_collect_observed_media` (transcript se). */
    private suspend fun collectObservedMedia(source: YuanbaoSource?): List<Pair<String, String>> {
        val store = transcriptStore ?: return emptyList()
        if (source == null) return emptyList()
        val history = try {
            store.loadTranscript(store.getOrCreateSessionId(source))
        } catch (e: Exception) {
            LOG.warning("Yuanbao observed-media hydration setup failed: ${e.message}")
            return emptyList()
        }
        val order = mutableListOf<YuanbaoYbresRef>()
        val seen = mutableSetOf<String>()
        for (msg in history.takeLast(YUANBAO_OBSERVED_MEDIA_LOOKBACK).asReversed()) {
            val content = msg["content"]?.toString().orEmpty()
            if ("|ybres:" !in content) continue
            for (ref in yuanbaoIterYbresRefs(content).asReversed()) {
                if (ref.rid !in seen) {
                    seen.add(ref.rid)
                    order.add(ref)
                }
                if (order.size >= YUANBAO_OBSERVED_MEDIA_MAX_PER_TURN) break
            }
            if (order.size >= YUANBAO_OBSERVED_MEDIA_MAX_PER_TURN) break
        }
        if (order.isEmpty()) return emptyList()
        return resolveYbresRefs(order.asReversed(), "observed-media")
    }

    /** DM quote fallback — asal `_collect_quote_local_media` (pehle se local paths). */
    private fun collectQuoteLocalMedia(ctx: YuanbaoInboundContext): List<Pair<String, String>> {
        val paths = mutableListOf<String>()
        val mimes = mutableListOf<String>()
        val replyId = ctx.replyToMessageId ?: return emptyList()
        val text = synchronized(msgContentCache) { msgContentCache[replyId] } ?: return emptyList()
        for (m in YUANBAO_LOCAL_MEDIA_REGEX.findAll(text)) {
            val kind = m.groupValues[1].trim().lowercase()
            val path = m.groupValues[2].trim()
            if (path.isEmpty() || path in paths || !File(path).exists()) continue
            paths.add(path)
            mimes.add(
                yuanbaoGuessMimeType(File(path).name)
                    .ifEmpty { if (kind == "image") "image/jpeg" else "application/octet-stream" }
            )
        }
        return paths.zip(mimes)
    }

    // -- Recall -------------------------------------------------------------
    // Asal `RecallGuardMiddleware`: A) transcript me ho → redact; B) na ho →
    // system note; C) process ho raha ho → interrupt + delayed redact.
    // Android roop: transcriptStore ho toh A/B/C waisa hi; na ho toh sirf
    // C (synthetic interrupt event) aur log — NOT DONE list me darj hai.

    private fun handleRecall(ctx: YuanbaoInboundContext) {
        val push = ctx.push ?: return
        val seqList: List<YuanbaoRecallEntry> = when (push.callbackCommand) {
            "Group.CallbackAfterRecallMsg" -> push.recallMsgSeqList ?: emptyList()
            else -> {
                val mid = push.msgId
                val seq = push.msgSeq
                if (mid.isNotEmpty() || seq != 0L) listOf(YuanbaoRecallEntry(msgSeq = seq, msgId = mid)) else emptyList()
            }
        }
        if (seqList.isEmpty()) {
            LOG.fine("Yuanbao recall callback with empty seq_list, skipping")
            return
        }
        val groupCode = push.groupCode.trim()
        val fromAccount = push.fromAccount.trim()
        for (entry in seqList) {
            val recalledId = entry.msgId.ifEmpty { entry.msgSeq.takeIf { it != 0L }?.toString().orEmpty() }
            if (recalledId.isEmpty()) continue
            val matchedKey = processingMsgIds.entries.firstOrNull { it.value == recalledId }?.key
            if (matchedKey != null) {
                interruptForRecall(ctx, matchedKey, recalledId, groupCode, fromAccount)
            } else {
                patchTranscriptForRecall(recalledId, groupCode, fromAccount, msgContentCache[recalledId])
            }
        }
    }

    private fun interruptForRecall(
        ctx: YuanbaoInboundContext, sessionKey: String, recalledId: String,
        groupCode: String, fromAccount: String
    ) {
        val where = if (groupCode.isNotEmpty()) "group $groupCode" else "direct chat with $fromAccount"
        val recallText = "[CRITICAL — MESSAGE RECALLED] The user message that triggered your current task " +
            "(message_id=\"$recalledId\") in $where has been recalled/withdrawn by the sender. " +
            "IGNORE any prior system note asking you to finish processing tool results — the original request is void. " +
            "Do NOT continue the task, do NOT call more tools, do NOT reference the recalled content. " +
            "Reply only with a brief acknowledgment such as \"The message has been recalled.\" in the " +
            "language the user was using."
        val source = yuanbaoBuildSource(
            chatId = if (groupCode.isNotEmpty()) "group:$groupCode" else "direct:$fromAccount",
            chatType = if (groupCode.isNotEmpty()) "group" else "dm",
            chatName = null, userId = fromAccount.ifEmpty { null }, userName = fromAccount.ifEmpty { null },
            threadId = if (groupCode.isNotEmpty()) "main" else null
        )
        val event = YuanbaoInboundEvent(
            text = recallText, type = YuanbaoInboundType.TEXT, source = source,
            messageId = recalledId, isInternal = true
        )
        scope.launch { runCatching { onMessage(event) } }
        LOG.info("Yuanbao recall interrupt: msg_id=$recalledId session=${sessionKey.take(30)}")
        val recalledText = processingMsgTexts[sessionKey].orEmpty()
        if (recalledText.isNotEmpty()) {
            scope.launch {
                // Delayed redact — asal `_schedule_content_redact` (30 x 0.5s poll).
                val store = transcriptStore ?: return@launch
                val sid = try {
                    store.getOrCreateSessionId(source)
                } catch (e: Exception) {
                    return@launch
                }
                repeat(30) {
                    delay(500)
                    val transcript = try {
                        store.loadTranscript(sid)
                    } catch (e: Exception) {
                        return@launch
                    }
                    val target = transcript.firstOrNull {
                        it["role"] == "user" && it["content"] == recalledText
                    } ?: return@repeat
                    val updated = transcript.map { if (it === target) yuanbaoRedactedRecallEntry(it) else it }
                    try {
                        store.rewriteTranscript(sid, updated)
                    } catch (e: Exception) {
                        LOG.warning("Yuanbao recall redact failed: ${e.message}")
                    }
                    return@launch
                }
            }
        }
    }

    private fun patchTranscriptForRecall(
        recalledId: String, groupCode: String, fromAccount: String, recalledContent: String?
    ) {
        val store = transcriptStore
        if (store == null) {
            LOG.info("Yuanbao recall: no transcript store, nothing to redact for msg_id=$recalledId")
            return
        }
        try {
            val source = yuanbaoBuildSource(
                chatId = if (groupCode.isNotEmpty()) "group:$groupCode" else "direct:$fromAccount",
                chatType = if (groupCode.isNotEmpty()) "group" else "dm",
                chatName = null, userId = fromAccount.ifEmpty { null }, userName = fromAccount.ifEmpty { null },
                threadId = if (groupCode.isNotEmpty()) "main" else null
            )
            val sid = store.getOrCreateSessionId(source)
            val transcript = store.loadTranscript(sid)
            val target = transcript.firstOrNull { it["message_id"]?.toString() == recalledId }
                ?: if (recalledContent != null) {
                    transcript.firstOrNull { it["role"] == "user" && it["content"] == recalledContent }
                } else null
            if (target != null) {
                val updated = transcript.map { if (it === target) yuanbaoRedactedRecallEntry(it) else it }
                store.rewriteTranscript(sid, updated)
                LOG.info("Yuanbao recall: redacted msg_id=$recalledId")
                return
            }
            store.appendToTranscript(
                sid,
                mapOf(
                    "role" to "system",
                    "timestamp" to java.time.Instant.now().toString(),
                    "content" to "[recall] message_id=\"$recalledId\" has been recalled; do not quote or reference it."
                )
            )
            LOG.info("Yuanbao recall: system note for msg_id=$recalledId (branch B)")
        } catch (e: Exception) {
            LOG.warning("Yuanbao recall: failed: ${e.message}")
        }
    }

    // -- Dispatch -------------------------------------------------------------

    /** Event dispatch — asal `DispatchMiddleware` (group: serial per session). */
    private suspend fun dispatch(ctx: YuanbaoInboundContext) {
        val source = ctx.source ?: return
        val sessionKey = source.sessionKey
        val msgType = when {
            ctx.mediaTypes.any { it.startsWith("application/") || it.startsWith("text/") } -> YuanbaoInboundType.DOCUMENT
            else -> when (ctx.msgType) {
                YuanbaoInboundType.CHAT_RECORD -> YuanbaoInboundType.TEXT
                else -> ctx.msgType
            }
        }
        val event = YuanbaoInboundEvent(
            text = ctx.rawText,
            type = msgType,
            source = source,
            messageId = ctx.msgId.ifEmpty { null },
            mediaPaths = ctx.mediaUrls.toList(),
            mediaTypes = ctx.mediaTypes.toList(),
            replyToMessageId = ctx.replyToMessageId,
            replyToText = ctx.replyToText,
            channelPrompt = ctx.channelPrompt,
            rawPush = ctx.push
        )
        if (ctx.msgId.isNotEmpty()) {
            processingMsgIds[sessionKey] = ctx.msgId
            processingMsgTexts[sessionKey] = ctx.rawText
            synchronized(msgContentCache) { msgContentCache[ctx.msgId] = ctx.rawText }
        }
        if (ctx.chatType == "group") {
            val lock = groupDispatchLocks.getOrPut(sessionKey) { Mutex() }
            scope.launch {
                lock.withLock {
                    dispatchToAgent(ctx, event, sessionKey)
                }
            }
        } else {
            scope.launch { dispatchToAgent(ctx, event, sessionKey) }
        }
        ctx.dispatched = true
    }

    /** Agent ko event do, jawab wapas usi chat me bhejo — asal `handle_message` flow ka Android roop. */
    private suspend fun dispatchToAgent(ctx: YuanbaoInboundContext, event: YuanbaoInboundEvent, sessionKey: String) {
        startSlowNotifier(event.source.chatId)
        try {
            val reply = runCatching { onMessage(event) }.getOrNull()
            if (!reply.isNullOrBlank()) {
                val result = send(event.source.chatId, reply)
                if (!result.success) {
                    LOG.warning("Yuanbao jawab bhejna fail (chat ${event.source.chatId}): ${result.error}")
                }
            }
        } finally {
            cancelSlowNotifier(event.source.chatId)
            val msgId = event.messageId
            if (msgId != null && processingMsgIds[sessionKey] == msgId) {
                processingMsgIds.remove(sessionKey)
                processingMsgTexts.remove(sessionKey)
            }
        }
    }

    // -- Outbound -------------------------------------------------------------
    // Asal `MessageSender` + `OutboundManager`: per-chat lock, chunked text
    // with retry, C2C/group encode, media handler strategies.

    /** Asal `send()` — text with auto-chunking + per-chat ordering. */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null,
        groupCode: String = ""
    ): YuanbaoSendResult {
        if (!connection.isSocketOpen()) return YuanbaoSendResult.notConnected()
        cancelSlowNotifier(chatId)
        val lock = chatLock(chatId)
        return lock.withLock {
            val contentToSend = yuanbaoStripCronWrapper(content)
            val chunks = yuanbaoTruncateMessage(contentToSend, YUANBAO_MAX_TEXT_CHUNK)
            LOG.info("Yuanbao truncate_message: input=${contentToSend.length} chars, max=$YUANBAO_MAX_TEXT_CHUNK, output=${chunks.size} chunk(s) sizes=${chunks.map { it.length }}")
            for ((i, chunk) in chunks.withIndex()) {
                val result = sendTextChunk(chatId, chunk, if (i == 0) replyTo else null, groupCode = groupCode)
                if (!result.success) return@withLock result
            }
            runCatching { sendHeartbeatOnce(chatId, YUANBAO_HEARTBEAT_FINISH) }
            YuanbaoSendResult.ok()
        }
    }

    /** Ek text chunk, retry ke saath — asal `send_text_chunk` (3x, backoff 1s/2s/4s). */
    suspend fun sendTextChunk(
        chatId: String, text: String, replyTo: String? = null,
        retry: Int = 3, groupCode: String = ""
    ): YuanbaoSendResult {
        var lastError = "Unknown error"
        for (attempt in 0 until retry) {
            try {
                val msgBody = if (chatId.startsWith("group:")) {
                    buildMsgBodyWithMentions(text, chatId.removePrefix("group:"))
                } else {
                    listOf(YuanbaoMsgBodyElement.text(text))
                }
                val raw = sendMsgBody(chatId, msgBody, replyTo, groupCode)
                if (raw.success) return raw
                lastError = raw.error ?: "Unknown error"
                LOG.warning("Yuanbao send_text_chunk attempt ${attempt + 1}/$retry failed: $lastError")
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                LOG.warning("Yuanbao send_text_chunk attempt ${attempt + 1}/$retry exception: $lastError")
            }
            if (attempt < retry - 1) delay((1L shl attempt) * 1000)
        }
        LOG.severe("Yuanbao send_text_chunk max retries ($retry) exceeded. Last error: $lastError")
        return YuanbaoSendResult.failed("Max retries exceeded: $lastError")
    }

    /** MsgBody ko C2C ya group me route karo — asal `_send_msg_body`. */
    suspend fun sendMsgBody(
        chatId: String, msgBody: List<YuanbaoMsgBodyElement>,
        replyTo: String? = null, groupCode: String = ""
    ): YuanbaoSendResult {
        return if (chatId.startsWith("group:")) {
            sendGroupMsgBody(chatId.removePrefix("group:"), msgBody, replyTo)
        } else {
            sendC2cMsgBody(chatId.removePrefix("direct:"), msgBody, groupCode = groupCode)
        }
    }

    /** @nickname patterns ko member cache se TIMCustomElem me badlo — asal `_build_msg_body_with_mentions`. */
    fun buildMsgBodyWithMentions(text: String, groupCode: String): List<YuanbaoMsgBodyElement> {
        val cached = memberCache[groupCode]
        val fresh = cached?.takeIf { System.currentTimeMillis() - it.first < YUANBAO_MEMBER_CACHE_TTL_SECONDS * 1000 }
        if (fresh == null) {
            if (cached != null) memberCache.remove(groupCode)
            return listOf(YuanbaoMsgBodyElement.text(text))
        }
        val nicknameToUid = mutableMapOf<String, Pair<String, String>>()
        for (m in fresh.second) {
            val nick = m.nickname.ifEmpty { m.nameCard }
            if (nick.isNotEmpty() && m.userId.isNotEmpty()) {
                nicknameToUid[nick.lowercase()] = nick to m.userId
            }
        }
        if (nicknameToUid.isEmpty()) return listOf(YuanbaoMsgBodyElement.text(text))
        val body = mutableListOf<YuanbaoMsgBodyElement>()
        val atRe = Regex("(?:(?<=\\s)|(?<=^))@(\\S+?)(?=\\s|$)")
        var lastIdx = 0
        for (match in atRe.findAll(text)) {
            val seg = text.substring(lastIdx, match.range.first).trim()
            if (seg.isNotEmpty()) body.add(YuanbaoMsgBodyElement.text(seg))
            val nickname = match.groupValues[1]
            val entry = nicknameToUid[nickname.lowercase()]
            if (entry != null) {
                val (realNick, uid) = entry
                val dataJson = buildString {
                    append("{\"elem_type\":1002,\"text\":")
                    append(PlatformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), JsonPrimitive("@$realNick")))
                    append(",\"user_id\":")
                    append(PlatformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), JsonPrimitive(uid)))
                    append("}")
                }
                body.add(
                    YuanbaoMsgBodyElement("TIMCustomElem", YuanbaoMsgContent(data = dataJson))
                )
            } else {
                body.add(YuanbaoMsgBodyElement.text("@$nickname"))
            }
            lastIdx = match.range.last + 1
        }
        val tail = text.substring(lastIdx).trim()
        if (tail.isNotEmpty()) body.add(YuanbaoMsgBodyElement.text(tail))
        return body.ifEmpty { listOf(YuanbaoMsgBodyElement.text(text)) }
    }

    /** C2C send — asal `send_c2c_msg_body`. */
    suspend fun sendC2cMsgBody(
        toAccount: String, msgBody: List<YuanbaoMsgBodyElement>, groupCode: String = ""
    ): YuanbaoSendResult {
        val reqId = "c2c_${YuanbaoSeq.next()}"
        val encoded = yuanbaoEncodeSendC2cMessage(
            toAccount = toAccount, msgBody = msgBody,
            fromAccount = botId.orEmpty(), msgId = reqId, groupCode = groupCode
        )
        return dispatchEncoded(encoded, reqId)
    }

    /** Group send — asal `send_group_msg_body`. */
    suspend fun sendGroupMsgBody(
        groupCode: String, msgBody: List<YuanbaoMsgBodyElement>, replyTo: String? = null
    ): YuanbaoSendResult {
        val reqId = "grp_${YuanbaoSeq.next()}"
        val encoded = yuanbaoEncodeSendGroupMessage(
            groupCode = groupCode, msgBody = msgBody,
            fromAccount = botId.orEmpty(), msgId = reqId, refMsgId = replyTo.orEmpty()
        )
        return dispatchEncoded(encoded, reqId)
    }

    /** Pre-encoded bytes WS se bhejo — asal `_dispatch_encoded`. */
    private suspend fun dispatchEncoded(encoded: ByteArray, reqId: String): YuanbaoSendResult {
        return try {
            val response = connection.sendBizRequest(encoded, reqId)
            YuanbaoSendResult.ok(messageId = response.head.msgId.ifEmpty { null })
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            YuanbaoSendResult.failed("Request timeout after ${YUANBAO_DEFAULT_SEND_TIMEOUT_MS / 1000}s", retryable = true)
        } catch (e: Exception) {
            YuanbaoSendResult.failed(e.message ?: e.javaClass.simpleName, retryable = true)
        }
    }

    // -- Media sends (asal `MediaSendHandler` strategies) --------------------

    /** Media validate karo — asal `MessageSender.validate_media`. */
    fun validateMedia(fileBytes: ByteArray?, filename: String, maxSizeMb: Int = YUANBAO_MEDIA_MAX_SIZE_MB): String? {
        if (fileBytes == null || fileBytes.isEmpty()) return "Empty file: $filename"
        if (fileBytes.size > maxSizeMb * 1024 * 1024) {
            return "File too large: $filename (${fileBytes.size / 1024.0 / 1024.0}MB > ${maxSizeMb}MB)"
        }
        return null
    }

    private suspend fun uploadAndDispatch(
        chatId: String, fileBytes: ByteArray, filename: String, contentType: String,
        replyTo: String?, caption: String?,
        buildBody: (YuanbaoCosUploadResult, String, String, String) -> List<YuanbaoMsgBodyElement>
    ): YuanbaoSendResult {
        if (!connection.isSocketOpen()) return YuanbaoSendResult.notConnected()
        cancelSlowNotifier(chatId)
        val validationError = validateMedia(fileBytes, filename)
        if (validationError != null) return YuanbaoSendResult.failed(validationError)
        return try {
            val tokenData = getCachedToken()
            val credentials = yuanbaoGetCosCredentials(
                appKey = config.appId, apiDomain = config.apiDomain, token = tokenData.token,
                filename = filename, botId = tokenData.botId.ifEmpty { botId.orEmpty() },
                routeEnv = config.routeEnv, http = http
            )
            val upload = yuanbaoUploadToCos(
                fileBytes = fileBytes, filename = filename, contentType = contentType,
                credentials = credentials, bucket = credentials.bucketName,
                region = credentials.region, http = http
            )
            val fileUuid = yuanbaoMd5Hex(fileBytes)
            val msgBody = buildBody(upload, fileUuid, filename, contentType).toMutableList()
            if (!caption.isNullOrEmpty()) msgBody.add(YuanbaoMsgBodyElement.text(caption))
            val lock = chatLock(chatId)
            lock.withLock { sendMsgBody(chatId, msgBody, replyTo) }
        } catch (e: Exception) {
            LOG.severe("Yuanbao media send failed: ${e.message}")
            YuanbaoSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** URL se image — asal `send_image` (download → COS → TIMImageElem). */
    suspend fun sendImage(chatId: String, imageUrl: String, caption: String? = null, replyTo: String? = null): YuanbaoSendResult {
        return try {
            val (bytes, contentType) = yuanbaoDownloadUrl(imageUrl, maxSizeMb = YUANBAO_MEDIA_MAX_SIZE_MB, http = http)
            val mime = contentType.ifEmpty { yuanbaoGuessMimeType(imageUrl.substringBefore('?')) }
                .ifEmpty { "image/jpeg" }
            val filename = imageUrl.substringBefore('?').substringAfterLast('/').ifEmpty { "image.jpg" }
            uploadAndDispatch(chatId, bytes, filename, mime, replyTo, caption) { upload, uuid, name, mimeType ->
                yuanbaoBuildImageMsgBody(
                    url = upload.url, uuid = uuid, filename = name, size = upload.size,
                    width = upload.width, height = upload.height, mimeType = mimeType
                )
            }
        } catch (e: Exception) {
            YuanbaoSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Local image file — asal `send_image_file`. */
    suspend fun sendImageFileInternal(chatId: String, imagePath: String, caption: String? = null, replyTo: String? = null): YuanbaoSendResult {
        val file = File(imagePath)
        if (!file.isFile) return YuanbaoSendResult.failed("File not found: $imagePath")
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            return YuanbaoSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
        val filename = file.name.ifEmpty { "image.jpg" }
        return uploadAndDispatch(chatId, bytes, filename, yuanbaoGuessMimeType(filename).ifEmpty { "image/jpeg" }, replyTo, caption) { upload, uuid, name, mimeType ->
            yuanbaoBuildImageMsgBody(
                url = upload.url, uuid = uuid, filename = name, size = upload.size,
                width = upload.width, height = upload.height, mimeType = mimeType
            )
        }
    }

    /** Local file/document — asal `send_document`. */
    suspend fun sendDocumentInternal(chatId: String, filePath: String, filename: String? = null, caption: String? = null, replyTo: String? = null): YuanbaoSendResult {
        val file = File(filePath)
        if (!file.isFile) return YuanbaoSendResult.failed("File not found: $filePath")
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            return YuanbaoSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
        val name = filename ?: file.name.ifEmpty { "document" }
        return uploadAndDispatch(chatId, bytes, name, yuanbaoGuessMimeType(name), replyTo, caption) { upload, uuid, fname, _ ->
            yuanbaoBuildFileMsgBody(url = upload.url, filename = fname, uuid = uuid, size = upload.size)
        }
    }

    /** Sticker/emoji — asal `send_sticker` (TIMFaceElem, COS upload nahi). */
    suspend fun sendStickerInternal(
        chatId: String, stickerName: String? = null, faceIndex: Int? = null, replyTo: String? = null
    ): YuanbaoSendResult {
        if (!connection.isSocketOpen()) return YuanbaoSendResult.notConnected()
        cancelSlowNotifier(chatId)
        val msgBody: List<YuanbaoMsgBodyElement> = try {
            when {
                stickerName != null -> {
                    val sticker = yuanbaoGetStickerByName(stickerName)
                        ?: return YuanbaoSendResult.failed("Sticker not found: '$stickerName'")
                    yuanbaoBuildStickerMsgBody(sticker)
                }
                faceIndex != null -> yuanbaoBuildFaceMsgBody(faceIndex = faceIndex)
                else -> yuanbaoBuildStickerMsgBody(yuanbaoGetRandomSticker())
            }
        } catch (e: Exception) {
            return YuanbaoSendResult.failed(e.message ?: e.javaClass.simpleName)
        }
        val lock = chatLock(chatId)
        return lock.withLock { sendMsgBody(chatId, msgBody, replyTo) }
    }

    /** send_message tool entry — asal `MessageSender.send_direct` (text pehle, phir media files). */
    suspend fun sendDirect(chatId: String, message: String, mediaFiles: List<Pair<String, Boolean>> = emptyList()): Map<String, Any?> {
        var lastResult: YuanbaoSendResult? = null
        if (message.isNotBlank()) {
            lastResult = send(chatId, message)
            if (!lastResult.success) return mapOf("error" to "Yuanbao send failed: ${lastResult.error}")
        }
        for ((mediaPath, _) in mediaFiles) {
            val ext = File(mediaPath).extension.lowercase().let { if (it.isEmpty()) "" else ".$it" }
            val send = if (ext in setOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp")) {
                sendImageFileInternal(chatId, mediaPath)
            } else {
                sendDocumentInternal(chatId, mediaPath)
            }
            lastResult = send
            if (!send.success) return mapOf("error" to "Yuanbao media send failed: ${send.error}")
        }
        if (lastResult == null) return mapOf("error" to "No deliverable text or media remained after processing")
        return mapOf("success" to true, "platform" to "yuanbao", "chat_id" to chatId, "message_id" to lastResult.messageId)
    }

    // -- Tools seam (com.hermes.agent.tools.YuanbaoAdapter) ------------------
    // Yb* tools inhe bulate hain; `YuanbaoAdapterHolder` me register karna
    // HermesApp ki wiring hai (pending).

    override suspend fun queryGroupInfo(groupCode: String): Map<String, Any?>? =
        queryGroupInfoInternal(groupCode)?.let { info ->
            mapOf(
                "code" to info.code,
                "message" to info.message,
                "group_name" to info.groupName,
                "owner_id" to info.ownerId,
                "owner_nickname" to info.ownerNickname,
                "member_count" to info.memberCount,
                "group_code" to groupCode
            )
        }

    override suspend fun getGroupMemberList(groupCode: String, offset: Int, limit: Int): Map<String, Any?>? =
        getGroupMemberListInternal(groupCode, offset, limit)?.let { list ->
            mapOf(
                "code" to list.code,
                "message" to list.message,
                "members" to list.members.map { m ->
                    mapOf(
                        "user_id" to m.userId, "nickname" to m.nickname, "role" to m.role,
                        "join_time" to m.joinTime, "name_card" to m.nameCard
                    )
                },
                "next_offset" to list.nextOffset,
                "is_complete" to list.isComplete
            )
        }

    override suspend fun sendSticker(chatId: String, stickerName: String?, faceIndex: Int?, replyTo: String?): ToolsYuanbaoSendResult {
        val r = sendStickerInternal(chatId, stickerName, faceIndex, replyTo)
        return ToolsYuanbaoSendResult(success = r.success, messageId = r.messageId, error = r.error)
    }

    override suspend fun sendDm(userId: String, text: String, groupCode: String): ToolsYuanbaoSendResult {
        val r = sendDmInternal(userId, text, groupCode)
        return ToolsYuanbaoSendResult(success = r.success, messageId = r.messageId, error = r.error)
    }

    override suspend fun sendImageFile(chatId: String, imagePath: String, groupCode: String): ToolsYuanbaoSendResult {
        val r = sendImageFileInternal(chatId, imagePath)
        return ToolsYuanbaoSendResult(success = r.success, messageId = r.messageId, error = r.error)
    }

    override suspend fun sendDocument(chatId: String, filePath: String, groupCode: String): ToolsYuanbaoSendResult {
        val r = sendDocumentInternal(chatId, filePath)
        return ToolsYuanbaoSendResult(success = r.success, messageId = r.messageId, error = r.error)
    }

    // -- Group queries ---------------------------------------------------------

    /** WS query — asal `_ws_query` (status != 0 par null, timeout par null). */
    private suspend fun <T> wsQueryGeneric(
        label: String, groupCode: String, encoded: ByteArray,
        decodeRsp: (ByteArray) -> T?, empty: T
    ): T? {
        if (!connection.isSocketOpen()) return null
        return try {
            val reqId = yuanbaoDecodeConnMsg(encoded).head.msgId
            val response = connection.sendBizRequest(encoded, reqId)
            val status = response.head.status
            if (status != 0L) {
                LOG.warning("Yuanbao $label failed: status=$status")
                return null
            }
            val bizData = response.data
            if (bizData.isNotEmpty()) decodeRsp(bizData) else empty
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            LOG.warning("Yuanbao $label timeout: group=$groupCode")
            null
        } catch (e: Exception) {
            LOG.warning("Yuanbao $label failed: ${e.message}")
            null
        }
    }

    /** Group info — asal `query_group_info`. */
    suspend fun queryGroupInfoInternal(groupCode: String): YuanbaoGroupInfo? =
        wsQueryGeneric(
            "query_group_info", groupCode, yuanbaoEncodeQueryGroupInfo(groupCode),
            { data -> yuanbaoDecodeQueryGroupInfoRsp(data) },
            YuanbaoGroupInfo(groupName = "", ownerId = "", ownerNickname = "", memberCount = 0)
        )

    /** Group member list — asal `get_group_member_list` (member cache bharta hai). */
    suspend fun getGroupMemberListInternal(groupCode: String, offset: Int = 0, limit: Int = 200): YuanbaoGroupMemberList? {
        val result = wsQueryGeneric(
            "get_group_member_list", groupCode,
            yuanbaoEncodeGetGroupMemberList(groupCode, offset, limit),
            { data -> yuanbaoDecodeGetGroupMemberListRsp(data) },
            YuanbaoGroupMemberList(members = emptyList(), nextOffset = 0, isComplete = true)
        )
        if (result != null && result.members.isNotEmpty()) {
            memberCache[groupCode] = System.currentTimeMillis() to result.members
        }
        return result
    }

    /** Proactive C2C DM — asal `send_dm` (text cap DM_MAX_CHARS, access check). */
    suspend fun sendDmInternal(userId: String, text: String, groupCode: String = ""): YuanbaoSendResult {
        if (!accessPolicy.isDmAllowed(userId)) {
            return YuanbaoSendResult.failed("DM access denied for this user")
        }
        val capped = if (text.length > YUANBAO_DM_MAX_CHARS) {
            text.take(YUANBAO_DM_MAX_CHARS) + YUANBAO_TRUNCATED_SUFFIX
        } else text
        return send("direct:$userId", capped, groupCode = groupCode)
    }

    /** Chat info — asal `get_chat_info`. */
    fun getChatInfo(chatId: String): Map<String, Any?> =
        mapOf("name" to chatId, "type" to if (chatId.startsWith("group:")) "group" else "dm")

    // -- Typing / heartbeat / slow notifier -----------------------------------

    /** Typing shuru — asal `send_typing` (RUNNING heartbeat). */
    suspend fun sendTyping(chatId: String) {
        runCatching { startReplyHeartbeat(chatId) }
    }

    /** Typing band — asal `stop_typing` (FINISH nahi — send() FINISH bhejta hai). */
    suspend fun stopTyping(chatId: String) {
        runCatching { stopReplyHeartbeat(chatId, sendFinish = false) }
    }

    /** Ek heartbeat bhejo — asal `HeartbeatManager.send_heartbeat_once`. */
    suspend fun sendHeartbeatOnce(chatId: String, heartbeatVal: Int) {
        val bot = botId ?: return
        if (!connection.isSocketOpen()) return
        try {
            val encoded = if (chatId.startsWith("group:")) {
                yuanbaoEncodeSendGroupHeartbeat(fromAccount = bot, groupCode = chatId.removePrefix("group:"), heartbeat = heartbeatVal)
            } else {
                yuanbaoEncodeSendPrivateHeartbeat(fromAccount = bot, toAccount = chatId.removePrefix("direct:"), heartbeat = heartbeatVal)
            }
            connection.sendRaw(encoded)
        } catch (e: Exception) {
            LOG.fine("Yuanbao send_heartbeat_once failed: ${e.message}")
        }
    }

    /** RUNNING heartbeat shuru/renew karo — asal `HeartbeatManager.start`. */
    private fun startReplyHeartbeat(chatId: String) {
        if (!connection.isSocketOpen() || botId.isNullOrEmpty()) return
        replyHeartbeatLastActive[chatId] = System.currentTimeMillis()
        val existing = replyHeartbeatJobs[chatId]
        if (existing == null || existing.isCompleted) {
            replyHeartbeatJobs[chatId] = scope.launch { replyHeartbeatWorker(chatId) }
        }
    }

    /** RUNNING har 2s; 30s bina renewal ya WS loss par FINISH — asal `_worker`. */
    private suspend fun replyHeartbeatWorker(chatId: String) {
        var cancelled = false
        try {
            sendHeartbeatOnce(chatId, YUANBAO_HEARTBEAT_RUNNING)
            while (true) {
                delay(YUANBAO_REPLY_HEARTBEAT_INTERVAL_MS)
                val lastActive = replyHeartbeatLastActive[chatId] ?: 0L
                if (System.currentTimeMillis() - lastActive > YUANBAO_REPLY_HEARTBEAT_TIMEOUT_MS ||
                    !connection.isSocketOpen()
                ) break
                sendHeartbeatOnce(chatId, YUANBAO_HEARTBEAT_RUNNING)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled = true
            throw e
        } catch (e: Exception) {
            // ignore — worker khatm
        } finally {
            if (!cancelled) {
                runCatching { sendHeartbeatOnce(chatId, YUANBAO_HEARTBEAT_FINISH) }
            }
            replyHeartbeatJobs.remove(chatId)
            replyHeartbeatLastActive.remove(chatId)
        }
    }

    /** RUNNING band karo, optional FINISH — asal `HeartbeatManager.stop`. */
    private suspend fun stopReplyHeartbeat(chatId: String, sendFinish: Boolean = true) {
        val task = replyHeartbeatJobs.remove(chatId)
        task?.cancel()
        if (sendFinish) sendHeartbeatOnce(chatId, YUANBAO_HEARTBEAT_FINISH)
    }

    /** Slow-response notifier shuru — asal `SlowResponseNotifier.start`. */
    private fun startSlowNotifier(chatId: String) {
        cancelSlowNotifier(chatId)
        slowNotifierJobs[chatId] = scope.launch {
            try {
                delay(YUANBAO_SLOW_RESPONSE_TIMEOUT_MS)
                LOG.info("Yuanbao agent response exceeded 120s for $chatId, sending wait notice")
                sendTextChunk(chatId, YUANBAO_SLOW_RESPONSE_NOTICE_ZH)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.fine("Yuanbao slow-response notifier failed: ${e.message}")
            }
        }
    }

    /** Slow-response notifier band — asal `SlowResponseNotifier.cancel`. */
    private fun cancelSlowNotifier(chatId: String) {
        slowNotifierJobs.remove(chatId)?.cancel()
    }
}

/** 4-tuple helper — resolve batch ke (kind, filename, rid, key) items ke liye. */
private data class Tuple4<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
