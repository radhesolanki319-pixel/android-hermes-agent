package com.hermes.agent.plugins.platforms.discord

import android.util.Base64
import android.util.Log
import com.hermes.agent.tools.truncateMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Discord send pipeline — asal adapter ke `send()` / `edit_message()` /
// `_edit_overflow_split()` / `adapter_media.py` ka roop.
//
// Kram: khaali text chhodo → channel resolve (cache + REST) → forum
// ho toh thread post → chunk karo (2000, cap 8) → reply anchor ke
// saath ek-ek chunk bhejo → reply anchor reject ho toh bina anchor
// dobara → galti ko typed `DiscordSendResult` me badlo.
// `message_id` hamesha PEHLA chunk hota hai (Telegram se ulta — asal
// Discord contract: `message_ids[0]`).

/** Send ke natije — asal `SendResult` ka Discord hissa. */
data class DiscordSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val retryable: Boolean = false,
    val retryAfterSeconds: Double? = null,
    /** Asal `error_kind` — too_long / bad_format / forbidden / not_found / rate_limited / transient / unknown. */
    val errorKind: String? = null,
    /** Split payload ke saare ids; `messageId` pehla wala. */
    val continuationMessageIds: List<String> = emptyList(),
    /** Asal `raw_response["partial_overflow"]` — tail bacha hai. */
    val partialOverflow: Boolean = false,
    val rawResponse: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun ok(messageId: String?, continuations: List<String> = emptyList(), raw: Map<String, Any?> = emptyMap()) =
            DiscordSendResult(success = true, messageId = messageId, continuationMessageIds = continuations, rawResponse = raw)

        fun failed(error: String, retryable: Boolean = false, retryAfterSeconds: Double? = null, kind: String? = null) =
            DiscordSendResult(
                success = false, error = error, retryable = retryable,
                retryAfterSeconds = retryAfterSeconds,
                errorKind = kind ?: classifyDiscordSendError(error)
            )
    }
}

/** Asal `_prompt_target_id` — metadata thread_id jeetta hai, warna chat_id. */
fun discordPromptTargetId(chatId: String, metadata: Map<String, Any?>?): String {
    val threadId = metadata?.get("thread_id")?.toString()?.ifBlank { null }
    return threadId ?: chatId
}

/** Asal `discord_channel_id_from_link` — channel link se id nikalo. */
fun discordChannelIdFromLink(text: String): String? {
    val match = Regex("discord(?:app)?\\.com/channels/\\d+/(\\d+)").find(text.trim()) ?: return null
    return match.groupValues[1]
}

/** Asal `is_safe_url` ka core — http/https + host, localhost nahi. */
fun discordIsSafeUrl(url: String): Boolean {
    return try {
        val parsed = java.net.URL(url)
        (parsed.protocol == "http" || parsed.protocol == "https") &&
            parsed.host.isNotBlank() &&
            parsed.host != "localhost" && !parsed.host.startsWith("127.") &&
            parsed.host != "[::1]"
    } catch (e: Exception) {
        false
    }
}

/**
 * Discord sender.
 *
 * @param guildFilesizeLimit guild boost wala upload limit (REST/gateway
 *   se aata hai); null = 20 MiB floor (asal `_discord_upload_limit_bytes`).
 */
class DiscordSender(
    private val client: DiscordApiClient,
    private val replyToMode: String = DISCORD_REPLY_TO_MODE_FIRST,
    private val guildFilesizeLimit: ((String?) -> Long?)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val channelCache = ConcurrentHashMap<String, DiscordChannel>()
    private val typingJobs = ConcurrentHashMap<String, Job>()
    private val lastOverflowPreview = ConcurrentHashMap<Pair<String, String>, String>()
    private val lastSelfMessageId = ConcurrentHashMap<String, String>()

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        for (job in typingJobs.values) job.cancel()
        typingJobs.clear()
        scope.cancel()
    }

    /** Channel resolve — cache pehle, REST miss par (asal `_resolve_channel`). */
    suspend fun resolveChannel(channelId: String): DiscordChannel? {
        val cleanId = discordChannelIdFromLink(channelId) ?: channelId
        channelCache[cleanId]?.let { return it }
        val fetched = withContext(Dispatchers.IO) {
            runCatching { client.fetchChannel(cleanId) }.getOrNull()
        } ?: return null
        channelCache[cleanId] = fetched
        return fetched
    }

    fun cacheChannel(channel: DiscordChannel) {
        channelCache[channel.id] = channel
    }

    /** Asal `_discord_upload_limit_bytes` — guild limit, 20 MiB floor. */
    fun uploadLimitBytes(channel: DiscordChannel?): Long {
        val guildLimit = channel?.guildId?.let { guildFilesizeLimit?.invoke(it) }
        if (guildLimit != null && guildLimit > 0) return maxOf(guildLimit, DISCORD_DEFAULT_UPLOAD_LIMIT_BYTES)
        return DISCORD_DEFAULT_UPLOAD_LIMIT_BYTES
    }

    /** Asal `format_message` — Discord fenced code native render karta hai, isliye as-is. */
    fun formatMessage(content: String): String = content

    /** Asal `_cap_split_chunks` — 8 se zyada tukde hon toh notice. */
    fun capSplitChunks(chunks: List<String>): List<String> {
        if (chunks.size <= DISCORD_MAX_SPLIT_MESSAGES) return chunks
        val kept = chunks.take(DISCORD_MAX_SPLIT_MESSAGES - 1).toMutableList()
        val droppedChars = chunks.drop(DISCORD_MAX_SPLIT_MESSAGES - 1).sumOf { it.length }
        kept.add(
            "\n\nResponse truncated: showing first ${DISCORD_MAX_SPLIT_MESSAGES} of ${chunks.size} " +
                "messages ($droppedChars chars omitted; full text is in session history)."
        )
        return kept
    }

    private fun replyReference(replyTo: String?, channel: DiscordChannel?): JsonObject? {
        if (replyTo.isNullOrBlank() || replyToMode == "off") return null
        return buildJsonObject {
            put("message_id", replyTo)
            channel?.id?.let { put("channel_id", it) }
            channel?.guildId?.let { put("guild_id", it) }
            put("fail_if_not_exists", false)
        }
    }

    /** Message post karo — content + optional reply anchor + embeds + components. */
    suspend fun postMessage(
        channelId: String,
        content: String?,
        reference: JsonObject? = null,
        embeds: List<JsonObject> = emptyList(),
        components: List<JsonObject> = emptyList()
    ): DiscordApiResult {
        val payload = buildJsonObject {
            if (content != null) put("content", content)
            if (reference != null) put("message_reference", reference)
            if (embeds.isNotEmpty()) put("embeds", JsonArray(embeds))
            if (components.isNotEmpty()) put("components", JsonArray(components))
        }
        return withContext(Dispatchers.IO) {
            client.callJson("POST", "/channels/$channelId/messages", payload)
        }
    }

    private fun messageIdOf(result: DiscordApiResult.Ok): String? =
        result.body["id"]?.jsonPrimitive?.contentOrNull

    /**
     * Asal `send()` — channel/thread me message bhejo. `metadata["thread_id"]`
     * jeetta hai; forum channel seedha send mana karta hai (thread post banta hai).
     */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): DiscordSendResult {
        if (content.isBlank()) {
            Log.w(TAG, "Khaali message chhoda (chat=$chatId)")
            return DiscordSendResult.failed("Refusing to send empty message")
        }
        val targetId = discordPromptTargetId(chatId, metadata)
        val channel = resolveChannel(targetId)
            ?: return DiscordSendResult.failed("Channel $targetId not found", kind = "not_found")
        if (channel.isForum) {
            return sendToForum(channel, content)
        }
        val formatted = formatMessage(content)
        val chunks = capSplitChunks(truncateMessage(formatted, DISCORD_MAX_MESSAGE_LENGTH))
        val messageIds = mutableListOf<String>()
        var reference = replyReference(replyTo, channel)
        for ((index, chunk) in chunks.withIndex()) {
            val chunkReference = when (replyToMode) {
                "all" -> reference
                else -> if (index == 0) reference else null
            }
            var result = postMessage(channel.id, chunk, chunkReference)
            if (result is DiscordApiResult.Error &&
                chunkReference != null && result.error.isReplyReferenceRejected
            ) {
                Log.w(TAG, "Reply target $replyTo ne reply anchor mana; bina anchor dobara bhej rahe hain")
                reference = null
                result = postMessage(channel.id, chunk, null)
            }
            when (result) {
                is DiscordApiResult.Ok -> {
                    messageIdOf(result)?.let { messageIds.add(it) }
                }
                is DiscordApiResult.Error -> {
                    val err = result.error
                    if (err.isRateLimit) {
                        return DiscordSendResult.failed(
                            "rate limited: ${err.message}", retryable = true,
                            retryAfterSeconds = err.retryAfterSeconds, kind = "rate_limited"
                        )
                    }
                    return DiscordSendResult.failed(
                        err.message, retryable = err.code == 0, kind = classifyDiscordSendError(err.message, err.code, err.discordCode)
                    )
                }
                else -> return DiscordSendResult.failed("unexpected response")
            }
        }
        if (messageIds.isNotEmpty()) {
            if (!discordMetadataMarksNonconversational(metadata) &&
                !discordLooksLikeNonconversationalHistoryMessage(content)
            ) {
                lastSelfMessageId[targetId] = messageIds.last()
            }
        }
        return DiscordSendResult.ok(
            messageIds.firstOrNull(),
            messageIds.drop(1),
            mapOf("message_ids" to messageIds)
        )
    }

    /** Asal `_send_to_forum` — forum thread post banao, starter = pehla chunk. */
    suspend fun sendToForum(channel: DiscordChannel, content: String): DiscordSendResult {
        val formatted = formatMessage(content)
        val chunks = capSplitChunks(truncateMessage(formatted, DISCORD_MAX_MESSAGE_LENGTH))
        val threadName = deriveDiscordForumThreadName(content)
        val createPayload = buildJsonObject {
            put("name", threadName)
            put("auto_archive_duration", 1440)
            put("message", buildJsonObject { put("content", chunks.firstOrNull() ?: threadName) })
        }
        val created = withContext(Dispatchers.IO) {
            client.callJson("POST", "/channels/${channel.id}/threads", createPayload)
        }
        if (created is DiscordApiResult.Error) {
            return DiscordSendResult.failed("Forum thread creation failed: ${created.error.message}")
        }
        val createdObj = (created as? DiscordApiResult.Ok)?.body ?: return DiscordSendResult.failed("Forum thread creation failed")
        val threadId = createdObj["id"]?.jsonPrimitive?.contentOrNull ?: return DiscordSendResult.failed("Forum thread creation failed")
        val starterId = createdObj["message"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull ?: threadId
        val messageIds = mutableListOf(starterId)
        val warnings = mutableListOf<String>()
        for (chunk in chunks.drop(1)) {
            val sent = postMessage(threadId, chunk)
            when (sent) {
                is DiscordApiResult.Ok -> messageIdOf(sent)?.let { messageIds.add(it) }
                is DiscordApiResult.Error -> warnings.add("Failed to send follow-up chunk to forum thread $threadId: ${sent.error.message}")
                else -> Unit
            }
        }
        val raw = mutableMapOf<String, Any?>("message_ids" to messageIds, "thread_id" to threadId)
        if (warnings.isNotEmpty()) raw["warnings"] = warnings
        return DiscordSendResult.ok(messageIds.firstOrNull(), messageIds.drop(1), raw)
    }

    /** Forum file post — asal `_forum_post_file`. */
    suspend fun forumPostFile(
        channel: DiscordChannel,
        content: String = "",
        threadName: String? = null,
        files: List<Pair<String, File>> = emptyList(),
        fileBytes: List<Pair<String, ByteArray>> = emptyList()
    ): DiscordSendResult {
        val name = threadName ?: deriveDiscordForumThreadName(content.ifBlank { "Hermes post" })
        val payload = buildJsonObject {
            put("name", name)
            put("auto_archive_duration", 1440)
            put("message", buildJsonObject { put("content", content) })
        }
        val result = if (fileBytes.isNotEmpty()) {
            withContext(Dispatchers.IO) { client.callMultipartBytes("POST", "/channels/${channel.id}/threads", payload, fileBytes) }
        } else if (files.isNotEmpty()) {
            withContext(Dispatchers.IO) { client.callMultipart("POST", "/channels/${channel.id}/threads", payload, files) }
        } else {
            withContext(Dispatchers.IO) { client.callJson("POST", "/channels/${channel.id}/threads", payload) }
        }
        if (result is DiscordApiResult.Error) {
            return DiscordSendResult.failed("Forum thread creation failed: ${result.error.message}")
        }
        val obj = (result as? DiscordApiResult.Ok)?.body ?: return DiscordSendResult.failed("Forum thread creation failed")
        val threadId = obj["id"]?.jsonPrimitive?.contentOrNull ?: return DiscordSendResult.failed("Forum thread creation failed")
        val starterId = obj["message"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull ?: threadId
        return DiscordSendResult.ok(starterId, raw = mapOf("message_ids" to listOf(starterId), "thread_id" to threadId))
    }

    /**
     * Asal `edit_message` — bheja hua message edit karo. Oversized text
     * mid-stream truncate hota hai (saturated preview dedup ke saath);
     * `finalize=true` par poora `_edit_overflow_split` se deliver hota hai.
     */
    suspend fun editMessage(
        chatId: String,
        messageId: String,
        content: String,
        finalize: Boolean = false
    ): DiscordSendResult {
        val channel = resolveChannel(chatId) ?: return DiscordSendResult.failed("Channel $chatId not found", kind = "not_found")
        val formatted = formatMessage(content)
        val previewKey = chatId to messageId
        if (finalize) lastOverflowPreview.remove(previewKey)
        if (formatted.length > DISCORD_MAX_MESSAGE_LENGTH) {
            if (finalize) return editOverflowSplit(channel, messageId, content)
            val truncated = truncateMessage(formatted, DISCORD_MAX_MESSAGE_LENGTH).firstOrNull() ?: formatted
            if (lastOverflowPreview[previewKey] == truncated) {
                return DiscordSendResult.ok(messageId)
            }
            val edited = patchMessage(channel.id, messageId, truncated)
            if (edited is DiscordApiResult.Error) {
                return DiscordSendResult.failed(edited.error.message, kind = classifyDiscordSendError(edited.error.message, edited.error.code, edited.error.discordCode))
            }
            lastOverflowPreview[previewKey] = truncated
            return DiscordSendResult.ok(messageId)
        }
        if (!finalize) lastOverflowPreview.remove(previewKey)
        val edited = patchMessage(channel.id, messageId, formatted)
        if (edited is DiscordApiResult.Error) {
            val err = edited.error
            if (err.isLengthOverflow) {
                if (finalize) return editOverflowSplit(channel, messageId, content)
                val truncated = truncateMessage(formatted, DISCORD_MAX_MESSAGE_LENGTH).firstOrNull() ?: formatted
                if (lastOverflowPreview[previewKey] == truncated) return DiscordSendResult.ok(messageId)
                patchMessage(channel.id, messageId, truncated)
                lastOverflowPreview[previewKey] = truncated
                return DiscordSendResult.ok(messageId)
            }
            return DiscordSendResult.failed(err.message, kind = classifyDiscordSendError(err.message, err.code, err.discordCode))
        }
        return DiscordSendResult.ok(messageId)
    }

    private suspend fun patchMessage(channelId: String, messageId: String, content: String): DiscordApiResult {
        val payload = buildJsonObject { put("content", content) }
        return withContext(Dispatchers.IO) {
            client.callJson("PATCH", "/channels/$channelId/messages/$messageId", payload)
        }
    }

    /** Asal `_edit_overflow_split` — chunk 1 edit, baaki replies ke roop me. */
    private suspend fun editOverflowSplit(
        channel: DiscordChannel,
        messageId: String,
        content: String
    ): DiscordSendResult {
        val formatted = formatMessage(content)
        val chunks = capSplitChunks(truncateMessage(formatted, DISCORD_MAX_MESSAGE_LENGTH))
        if (chunks.size <= 1) {
            val edited = patchMessage(channel.id, messageId, chunks.firstOrNull() ?: formatted)
            return if (edited is DiscordApiResult.Error) {
                DiscordSendResult.failed(edited.error.message)
            } else {
                DiscordSendResult.ok(messageId)
            }
        }
        val first = patchMessage(channel.id, messageId, chunks[0])
        if (first is DiscordApiResult.Error) {
            return DiscordSendResult.failed(first.error.message)
        }
        val continuationIds = mutableListOf<String>()
        var delivered = 1
        var prevId: String? = messageId
        for (chunk in chunks.drop(1)) {
            val reference = prevId?.let {
                buildJsonObject {
                    put("message_id", it)
                    put("channel_id", channel.id)
                    put("fail_if_not_exists", false)
                }
            }
            var sent = postMessage(channel.id, chunk, reference)
            if (sent is DiscordApiResult.Error) {
                sent = postMessage(channel.id, chunk, null)
            }
            when (sent) {
                is DiscordApiResult.Ok -> {
                    val id = messageIdOf(sent)
                    if (id != null) {
                        continuationIds.add(id)
                        delivered++
                        prevId = id
                    }
                }
                is DiscordApiResult.Error -> {
                    val lastId = continuationIds.lastOrNull() ?: messageId
                    return DiscordSendResult(
                        success = true, messageId = lastId,
                        continuationMessageIds = continuationIds,
                        partialOverflow = true,
                        rawResponse = mapOf(
                            "partial_overflow" to true,
                            "delivered_chunks" to delivered,
                            "total_chunks" to chunks.size,
                            "last_message_id" to lastId,
                            "continuation_message_ids" to continuationIds
                        )
                    )
                }
                else -> Unit
            }
        }
        val lastId = continuationIds.lastOrNull() ?: messageId
        if (!discordLooksLikeNonconversationalHistoryMessage(content)) {
            lastSelfMessageId[channel.id] = lastId
        }
        return DiscordSendResult.ok(lastId, continuationIds)
    }

    /** Asal `_add_reaction` / `_remove_reaction`. */
    suspend fun addReaction(channelId: String, messageId: String, emoji: String): Boolean {
        val encoded = java.net.URLEncoder.encode(emoji, "UTF-8")
        val result = withContext(Dispatchers.IO) {
            client.callJson("PUT", "/channels/$channelId/messages/$messageId/reactions/$encoded/@me")
        }
        return result is DiscordApiResult.Ok || result is DiscordApiResult.OkArray
    }

    suspend fun removeReaction(channelId: String, messageId: String, emoji: String): Boolean {
        val encoded = java.net.URLEncoder.encode(emoji, "UTF-8")
        val result = withContext(Dispatchers.IO) {
            client.callJson("DELETE", "/channels/$channelId/messages/$messageId/reactions/$encoded/@me")
        }
        return result is DiscordApiResult.Ok || result is DiscordApiResult.OkArray
    }

    /** Asal `send_typing` — har 12s POST typing; 429 par `retry_after` ruk kar dobara. */
    fun startTyping(chatId: String) {
        if (typingJobs.containsKey(chatId)) return
        typingJobs[chatId] = scope.launch {
            try {
                while (true) {
                    val result = withContext(Dispatchers.IO) {
                        client.callJson("POST", "/channels/$chatId/typing")
                    }
                    if (result is DiscordApiResult.Error) {
                        val retryAfter = result.error.retryAfterSeconds
                        if (result.error.isRateLimit && retryAfter != null) {
                            Log.w(TAG, "Typing rate-limited ($chatId); ${retryAfter}s baad dobara")
                            delay((retryAfter * 1000).toLong())
                            continue
                        }
                        return@launch
                    }
                    delay(12_000)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Typing loop fail ($chatId): ${e.message}")
            } finally {
                typingJobs.remove(chatId)
            }
        }
    }

    /** Asal `stop_typing`. */
    fun stopTyping(chatId: String) {
        typingJobs.remove(chatId)?.cancel()
    }

    /** Asal `get_chat_info`. */
    suspend fun getChatInfo(chatId: String): Map<String, Any?> {
        val channel = resolveChannel(chatId) ?: return mapOf("name" to chatId, "type" to "dm")
        val (chatType, name) = when {
            channel.isDm -> "dm" to (channel.recipients.firstOrNull()?.effectiveDisplayName ?: chatId)
            channel.isThread -> "thread" to (channel.name ?: chatId)
            else -> "channel" to (channel.name?.let { "#$it" } ?: chatId)
        }
        return mapOf(
            "name" to name,
            "type" to chatType,
            "guild_id" to channel.guildId,
            "guild_name" to null
        )
    }

    /** Last self message id — history backfill fast path ke liye. */
    fun lastSelfMessageId(chatId: String): String? = lastSelfMessageId[chatId]

    fun noteSelfMessageId(chatId: String, messageId: String) {
        lastSelfMessageId[chatId] = messageId
    }

    // -- Media ------------------------------------------------------------

    /** Asal `_reject_oversized_upload` — 413 se pehle hi mana karo + notice. */
    private suspend fun rejectOversizedUpload(
        channel: DiscordChannel,
        file: File,
        fileName: String,
        caption: String?
    ): DiscordSendResult? {
        val fileSize = try {
            file.length()
        } catch (e: Exception) {
            return DiscordSendResult.failed("Cannot stat file $fileName: ${e.message}")
        }
        val limit = uploadLimitBytes(channel)
        if (fileSize <= limit) return null
        val sizeMb = fileSize / (1024.0 * 1024.0)
        val limitMb = limit / (1024.0 * 1024.0)
        val error = "File too large for Discord upload: $fileName is ${"%.1f".format(sizeMb)} MB (limit ${"%.0f".format(limitMb)} MB)"
        Log.w(TAG, error)
        if (!channel.isForum) {
            send(channel.id, "File too large for Discord upload: $fileName is ${"%.1f".format(sizeMb)} MB (limit ${"%.0f".format(limitMb)} MB)")
        } else if (!caption.isNullOrBlank()) {
            sendToForum(channel, caption)
        }
        return DiscordSendResult.failed(error)
    }

    /** Asal `_send_file_attachment` — local file native attachment ke roop me. */
    suspend fun sendFileAttachment(
        chatId: String,
        filePath: String,
        caption: String? = null,
        fileName: String? = null,
        metadata: Map<String, Any?>? = null
    ): DiscordSendResult {
        val file = File(filePath)
        if (!file.isFile) return DiscordSendResult.failed("File not found: $filePath")
        val targetId = discordPromptTargetId(chatId, metadata)
        val channel = resolveChannel(targetId)
            ?: return DiscordSendResult.failed("Channel $targetId not found", kind = "not_found")
        val name = fileName ?: file.name
        rejectOversizedUpload(channel, file, name, caption)?.let { return it }
        val payload = buildJsonObject {
            if (!caption.isNullOrBlank()) put("content", caption)
        }
        if (channel.isForum) {
            return forumPostFile(channel, caption ?: "", files = listOf(name to file))
        }
        val result = withContext(Dispatchers.IO) {
            client.callMultipart("POST", "/channels/${channel.id}/messages", payload, listOf(name to file))
        }
        return resultToSendResult(result, name)
    }

    private fun resultToSendResult(result: DiscordApiResult, fileName: String): DiscordSendResult {
        return when (result) {
            is DiscordApiResult.Ok -> {
                val id = messageIdOf(result)
                if (id == null) {
                    DiscordSendResult.failed("Discord accepted the message but attached no files ($fileName)")
                } else {
                    DiscordSendResult.ok(id)
                }
            }
            is DiscordApiResult.Error -> DiscordSendResult.failed(
                result.error.message,
                kind = classifyDiscordSendError(result.error.message, result.error.code, result.error.discordCode)
            )
            else -> DiscordSendResult.failed("unexpected response")
        }
    }

    /** Asal `send_image_file` / `send_video` / `send_document`. */
    suspend fun sendImageFile(chatId: String, imagePath: String, caption: String? = null, metadata: Map<String, Any?>? = null): DiscordSendResult =
        sendFileAttachment(chatId, imagePath, caption, metadata = metadata)

    suspend fun sendVideo(chatId: String, videoPath: String, caption: String? = null, metadata: Map<String, Any?>? = null): DiscordSendResult =
        sendFileAttachment(chatId, videoPath, caption, metadata = metadata)

    suspend fun sendDocument(chatId: String, filePath: String, caption: String? = null, fileName: String? = null, metadata: Map<String, Any?>? = null): DiscordSendResult =
        sendFileAttachment(chatId, filePath, caption, fileName, metadata)

    /** Asal `_send_url_media` — URL download karke native attachment banao; fail par bare link. */
    private suspend fun sendUrlMedia(
        chatId: String,
        url: String,
        caption: String?,
        kind: String,
        fileNameFor: (String) -> String,
        metadata: Map<String, Any?>?
    ): DiscordSendResult {
        if (!discordIsSafeUrl(url)) {
            Log.w(TAG, "Unsafe $kind URL blocked: $url")
            return send(chatId, url)
        }
        val targetId = discordPromptTargetId(chatId, metadata)
        val channel = resolveChannel(targetId)
            ?: return DiscordSendResult.failed("Channel $targetId not found", kind = "not_found")
        val (status, data, contentType) = withContext(Dispatchers.IO) {
            client.readUrlWithRedirectGuard(url)
        }
        if (status != 200 || data == null) {
            Log.w(TAG, "$kind download fail (HTTP $status): $url")
            return send(chatId, url)
        }
        val fileName = fileNameFor(contentType ?: "image/png")
        val payload = buildJsonObject {
            if (!caption.isNullOrBlank()) put("content", caption)
        }
        if (channel.isForum) {
            return forumPostFile(channel, caption ?: "", fileBytes = listOf(fileName to data))
        }
        val result = withContext(Dispatchers.IO) {
            client.callMultipartBytes(
                "POST", "/channels/${channel.id}/messages", payload,
                listOf(fileName to data), listOf(contentType ?: "application/octet-stream")
            )
        }
        return resultToSendResult(result, fileName)
    }

    /** Asal `send_image` — image URL native attachment. */
    suspend fun sendImage(chatId: String, imageUrl: String, caption: String? = null, metadata: Map<String, Any?>? = null): DiscordSendResult =
        sendUrlMedia(chatId, imageUrl, caption, "image", { ct -> "image.${discordImageExtFromContentType(ct)}" }, metadata)

    /** Asal `send_animation` — GIF URL native attachment. */
    suspend fun sendAnimation(chatId: String, animationUrl: String, caption: String? = null, metadata: Map<String, Any?>? = null): DiscordSendResult =
        sendUrlMedia(chatId, animationUrl, caption, "animation", { "animation.gif" }, metadata)

    /**
     * Asal `send_multiple_images` — ek message me 10 tak images (URLs
     * download karke inline); chunk fail ho toh baaki per-image loop se.
     */
    suspend fun sendMultipleImages(
        chatId: String,
        images: List<Pair<String, String>>,
        metadata: Map<String, Any?>? = null,
        humanDelaySeconds: Double = 0.0
    ): DiscordSendResult {
        if (images.isEmpty()) return DiscordSendResult.failed("no images to send")
        val targetId = discordPromptTargetId(chatId, metadata)
        val channel = resolveChannel(targetId)
            ?: return DiscordSendResult.failed("Channel $targetId not found", kind = "not_found")
        var delivered = false
        for ((chunkIndex, chunk) in images.chunked(10).withIndex()) {
            if (humanDelaySeconds > 0 && chunkIndex > 0) delay((humanDelaySeconds * 1000).toLong())
            val files = mutableListOf<Pair<String, ByteArray>>()
            val contentTypes = mutableListOf<String>()
            val captions = mutableListOf<String>()
            val skipNotices = mutableListOf<String>()
            for ((imageUrl, altText) in chunk) {
                if (altText.isNotBlank()) captions.add(altText)
                if (imageUrl.startsWith("file://")) {
                    val localPath = imageUrl.removePrefix("file://")
                    val localFile = File(localPath)
                    if (!localFile.isFile) {
                        Log.w(TAG, "Missing image skip: $localPath")
                        continue
                    }
                    val limit = uploadLimitBytes(channel)
                    if (localFile.length() > limit) {
                        skipNotices.add("Image skipped — too large: ${localFile.name}")
                        continue
                    }
                    files.add(localFile.name to localFile.readBytes())
                    contentTypes.add("image/${discordImageExtFromContentType(localFile.name)}")
                } else {
                    if (!discordIsSafeUrl(imageUrl)) {
                        Log.w(TAG, "Unsafe image URL blocked")
                        continue
                    }
                    val (status, data, contentType) = withContext(Dispatchers.IO) {
                        client.readUrlWithRedirectGuard(imageUrl)
                    }
                    if (status != 200 || data == null) {
                        Log.w(TAG, "Image download fail (HTTP $status)")
                        continue
                    }
                    val ext = discordImageExtFromContentType(contentType ?: "image/png")
                    files.add("image_${files.size}.$ext" to data)
                    contentTypes.add(contentType ?: "image/png")
                }
            }
            if (files.isEmpty()) {
                if (skipNotices.isNotEmpty() && !channel.isForum) {
                    send(channel.id, skipNotices.joinToString("\n"))
                } else if (captions.isNotEmpty()) {
                    if (channel.isForum) sendToForum(channel, captions[0]) else send(channel.id, captions[0])
                }
                continue
            }
            val content = buildString {
                if (captions.isNotEmpty()) append(captions[0])
                if (skipNotices.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append(skipNotices.joinToString("\n"))
                }
            }.ifBlank { null }
            val payload = buildJsonObject {
                if (content != null) put("content", content)
            }
            val result = if (channel.isForum) {
                forumPostFile(channel, content ?: "", fileBytes = files)
            } else {
                val r = withContext(Dispatchers.IO) {
                    client.callMultipartBytes("POST", "/channels/${channel.id}/messages", payload, files, contentTypes)
                }
                resultToSendResult(r, "image")
            }
            if (result.success) delivered = true
        }
        return DiscordSendResult(success = delivered, error = if (delivered) null else "all images failed to send")
    }

    /**
     * Asal `send_voice` — audio file native voice message ke roop me
     * (flags=8192); fail ho toh saada file attachment.
     */
    suspend fun sendVoice(
        chatId: String,
        audioPath: String,
        caption: String? = null,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): DiscordSendResult {
        val file = File(audioPath)
        if (!file.isFile) return DiscordSendResult.failed("Audio file not found: $audioPath")
        val targetId = discordPromptTargetId(chatId, metadata)
        val channel = resolveChannel(targetId)
            ?: return DiscordSendResult.failed("Channel $targetId not found", kind = "not_found")
        rejectOversizedUpload(channel, file, file.name, caption)?.let { return it }
        val fileData = withContext(Dispatchers.IO) { runCatching { file.readBytes() }.getOrNull() }
            ?: return DiscordSendResult.failed("Cannot read audio file: $audioPath")
        // Native voice message attempt (flags=8192) — duration ka andaaz
        // asal fallback jaisa (len/2000).
        val durationSecs = maxOf(1.0, fileData.size / 2000.0)
        val waveform = Base64.encodeToString(ByteArray(256) { 128.toByte() }, Base64.NO_WRAP)
        val reference = replyReference(replyTo, channel)
        val payload = buildJsonObject {
            put("flags", 8192)
            put("attachments", buildJsonObject {
                put("id", "0")
                put("filename", "voice-message.ogg")
                put("duration_secs", durationSecs)
                put("waveform", waveform)
            })
            if (reference != null) put("message_reference", reference)
        }
        if (channel.isForum) {
            return forumPostFile(channel, caption ?: "", fileBytes = listOf("voice-message.ogg" to fileData))
        }
        val voiceResult = withContext(Dispatchers.IO) {
            client.callMultipartBytes(
                "POST", "/channels/${channel.id}/messages", payload,
                listOf("voice-message.ogg" to fileData), listOf("audio/ogg")
            )
        }
        if (voiceResult is DiscordApiResult.Ok) {
            return DiscordSendResult.ok(messageIdOf(voiceResult))
        }
        Log.w(TAG, "Voice message flag fail — file fallback: ${(voiceResult as? DiscordApiResult.Error)?.error?.message}")
        return sendFileAttachment(chatId, audioPath, caption, metadata = metadata)
    }

    companion object {
        private const val TAG = "DiscordSender"
    }
}
