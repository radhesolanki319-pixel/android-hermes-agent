package com.hermes.agent.gateway.platforms.yuanbao

// Inbound event + pipeline context — asal `gateway/platforms/event.py`
// ka `MessageEvent` / `SessionSource` aur `yuanbao.py` ka `InboundContext`
// ka Android roop (Telegram ke `TelegramInboundEvent` jaisa).
//
// Session routing: chat_id `group:<code>` ya `direct:<account>` hota hai;
// session key `yuanbao:<chat_id>` (group me `:main` thread ke saath,
// asal `build_source(thread_id="main")` jaisa).

/** Message ka source — asal `SessionSource` ka Yuanbao hissa. */
data class YuanbaoSource(
    val chatId: String,
    val chatName: String?,
    /** "dm" ya "group". */
    val chatType: String,
    val userId: String?,
    val userName: String?,
    /** Group me "main", DM me null (asal `build_source` jaisa). */
    val threadId: String?,
    val messageId: String = ""
) {
    /** Session key — asal `_source_session_key` jaisa: `yuanbao:<chat_id>[:main]`. */
    val sessionKey: String
        get() = if (threadId != null) "yuanbao:$chatId:$threadId" else "yuanbao:$chatId"
}

/** Normalized inbound event — agent ko yahi milta hai. */
data class YuanbaoInboundEvent(
    /** Model ko dikhne wala text (media anchors patch karke). */
    val text: String,
    val type: YuanbaoInboundType,
    val source: YuanbaoSource,
    val messageId: String? = null,
    /** Local file paths (vision ke liye) — download ke baad. */
    val mediaPaths: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val replyToMessageId: String? = null,
    val replyToText: String? = null,
    /** Per-channel ephemeral system prompt (group @bot turns). */
    val channelPrompt: String? = null,
    /** Kachcha push (debug ke liye). */
    val rawPush: YuanbaoInboundPush? = null,
    /** Epoch millis. */
    val timestampMillis: Long = System.currentTimeMillis(),
    /** Slash command hai ya nahi — asal `MessageEvent.is_command()`. */
    val isCommand: Boolean = text.trimStart().startsWith("/"),
    /** Synthetic/internal event (recall interrupt jaise) — asal `MessageEvent.internal`. */
    val isInternal: Boolean = false
) {
    /** Command ka naam ("/new foo" → "new"), nahi toh null. */
    fun getCommand(): String? {
        if (!isCommand) return null
        val raw = text.trimStart().split(" ", limit = 2)[0].substring(1).lowercase().split("@", limit = 2)[0]
        return if ("/" in raw || raw.isEmpty()) null else raw
    }

    /** Command ke baad wale args. */
    fun getCommandArgs(): String {
        if (!isCommand) return text
        val parts = text.trimStart().split(" ", limit = 2)
        return if (parts.size > 1) parts[1] else ""
    }

    val sessionId: String get() = source.sessionKey
}

/** Source banao — asal `build_source` (chat_id/chat_type/chat_name/user/thread). */
fun yuanbaoBuildSource(
    chatId: String,
    chatType: String,
    chatName: String?,
    userId: String?,
    userName: String?,
    threadId: String? = null,
    messageId: String = ""
): YuanbaoSource = YuanbaoSource(
    chatId = chatId,
    chatName = chatName,
    chatType = chatType,
    userId = userId,
    userName = userName,
    threadId = threadId,
    messageId = messageId
)

/**
 * Transcript store ka seam — asal `SessionStore` (state.db) ka woh hissa
 * jo Yuanbao adapter istemal karta hai: recall redact, observed-media
 * backfill, quote-media lookup, group observe. Android par yeh seam
 * HermesApp bharega; null ho toh woh steps degrade hokar skip hote hain
 * (kabhi crash nahi) — dekho `YuanbaoAdapter` ki NOT DONE list.
 */
interface YuanbaoTranscriptStore {
    /** Source ki session id lo ya banao. */
    fun getOrCreateSessionId(source: YuanbaoSource): String

    /** Transcript entries lo — har entry me "role", "content", "message_id" (optional). */
    fun loadTranscript(sessionId: String): List<Map<String, Any?>>

    /** Transcript me entry jodo. */
    fun appendToTranscript(sessionId: String, entry: Map<String, Any?>)

    /** Poora transcript dobara likho (recall redact ke liye). */
    fun rewriteTranscript(sessionId: String, transcript: List<Map<String, Any?>>)
}

/** Ek transcript entry — recall redact ke liye (content blank karke). */
fun yuanbaoRedactedRecallEntry(entry: Map<String, Any?>): Map<String, Any?> =
    entry + ("content" to YUANBAO_RECALL_REDACTED_TEXT)

/**
 * Inbound pipeline ka mutable context — asal `InboundContext`.
 * Pipeline ke stages is par likhte hain, registration order me.
 */
class YuanbaoInboundContext(
    val rawFrames: List<ByteArray>
) {
    var push: YuanbaoInboundPush? = null
    var decodedVia: String = ""
    var fromAccount: String = ""
    var groupCode: String = ""
    var groupName: String = ""
    var senderNickname: String = ""
    var msgBody: List<YuanbaoMsgBodyElement> = emptyList()
    var msgId: String = ""
    var cloudCustomData: String = ""
    var chatId: String = ""
    var chatType: String = ""
    var chatName: String = ""
    var rawText: String = ""
    var mediaRefs: MutableList<YuanbaoMediaRef> = mutableListOf()
    var forwardedRecords: YuanbaoForwardMsgData? = null
    var ownerCommand: String? = null
    var source: YuanbaoSource? = null
    var msgType: YuanbaoInboundType = YuanbaoInboundType.TEXT
    var replyToMessageId: String? = null
    var replyToText: String? = null
    var quoteMediaRefs: List<YuanbaoYbresRef> = emptyList()
    /** Resolved local paths — pehle apni media, phir quoted, phir observed. */
    var mediaUrls: MutableList<String> = mutableListOf()
    var mediaTypes: MutableList<String> = mutableListOf()
    var channelPrompt: String? = null
    /** Recall callback hai ya nahi (pipeline rokne ke liye). */
    var isRecall: Boolean = false
    /** Pipeline ne event dispatch kiya ya roka (observe-only / skip). */
    var dispatched: Boolean = false
    /** Group message sirf observe hua (agent ko nahi gaya). */
    var observedOnly: Boolean = false
}

/** Pipeline stage ka natija — aage badho ya ruko. */
enum class YuanbaoPipelineDecision { CONTINUE, STOP }

/**
 * Inbound pipeline — asal `InboundPipeline` + `InboundPipelineBuilder`
 * ka order (20 stages). Har stage ek function hai jo context par
 * likhta hai aur CONTINUE/STOP deta hai; STOP par aage ke stages
 * nahi chalte (asal `next_fn()` na bulane jaisa).
 */
object YuanbaoPipelineOrder {
    /** Asal `_DEFAULT_MIDDLEWARES` ka order — badalna mana hai. */
    val STAGE_NAMES: List<String> = listOf(
        "decode", "extract-fields", "recall_guard", "dedup", "skip-self",
        "chat-routing", "access-guard", "extract-content", "placeholder-filter",
        "owner-command", "build-source", "group-at-guard", "auto-sethome",
        "group-attribution", "classify-msg-type", "quote-context",
        "forwarded-records-parse", "media-resolve", "patch-anchors", "dispatch"
    )
}

/** Send ka natija — asal `SendResult` (base.py) ka chhota roop. */
data class YuanbaoSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    /** Transient galti — retry karna safe hai (asal `retryable`). */
    val retryable: Boolean = false
) {
    companion object {
        fun ok(messageId: String? = null) = YuanbaoSendResult(success = true, messageId = messageId)
        fun failed(error: String, retryable: Boolean = false) =
            YuanbaoSendResult(success = false, error = error, retryable = retryable)
        fun notConnected() = failed("Not connected", retryable = true)
    }
}
