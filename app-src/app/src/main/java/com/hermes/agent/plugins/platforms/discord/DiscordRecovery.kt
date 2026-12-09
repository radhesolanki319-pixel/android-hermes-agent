package com.hermes.agent.plugins.platforms.discord

import android.util.Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

// Discord reconnect recovery — asal `recovery.py`
// (`DiscordRecoveryStore`, SQLite) ka Android roop.
//
// Asal SQLite ledger hai; Android par Room SessionDB ke saath ek aur
// SQLite kholne ke bajaye Telegram sibling jaisa JSON-file ledger hai
// (wahi teen tables: messages / scans / cursors, 30-day retention).
// File `gateway/discord_message_recovery.json` me rehti hai.

/** Asal `_RETENTION_DAYS` — 30 din. */
const val DISCORD_RECOVERY_RETENTION_DAYS = 30L

/** Ek completed Discord message ka record — asal `discord_messages` row. */
data class DiscordRecoveryMessage(
    val messageId: String,
    val channelId: String?,
    val threadId: String?,
    val parentChannelId: String?,
    val authorId: String?,
    val createdAt: String?,
    val status: String,
    val replied: Boolean = false,
    val emojiAck: Boolean = false,
    val outageResponse: Boolean = false,
    val responseMessageId: String? = null,
    val attempts: Int = 0,
    val lastAttemptAt: String? = null,
    val lastError: String? = null,
    val updatedAt: String
)

/** Ek recovery scan ka record — asal `discord_recovery_scans` row. */
data class DiscordRecoveryScan(
    val scanId: String,
    val startedAt: String,
    val completedAt: String? = null,
    val status: String,
    val channels: List<String> = emptyList(),
    val windowSeconds: Double = 0.0,
    val limitCount: Int = 0,
    val scanned: Int = 0,
    val missed: Int = 0,
    val dispatched: Int = 0,
    val error: String? = null
)

/**
 * JSON-file recovery ledger. Saare writes ek lock ke andar hote hain
 * (asal `threading.Lock` jaisa); galti par default milta hai, kabhi
 * crash nahi (asal `call(fn, default)` jaisa).
 */
class DiscordRecoveryStore(private val homeDir: File?) {
    private val lock = Any()

    fun file(): File? = homeDir?.let { File(File(it, "gateway"), "discord_message_recovery.json") }

    private fun readRoot(): JsonObject {
        val file = file() ?: return buildJsonObject {}
        if (!file.isFile) return buildJsonObject {}
        return try {
            DiscordJson.parseToJsonElement(file.readText()) as? JsonObject ?: buildJsonObject {}
        } catch (e: Exception) {
            Log.w(TAG, "Recovery ledger padhna fail: ${e.message}")
            buildJsonObject {}
        }
    }

    private fun writeRoot(root: JsonObject) {
        val file = file() ?: return
        try {
            file.parentFile?.mkdirs()
            file.writeText(DiscordJson.encodeToString(JsonObject.serializer(), root))
        } catch (e: Exception) {
            Log.w(TAG, "Recovery ledger likhna fail: ${e.message}")
        }
    }

    private fun retentionCutoffMillis(): Long =
        System.currentTimeMillis() - DISCORD_RECOVERY_RETENTION_DAYS * 24 * 60 * 60 * 1000

    private fun prune(root: JsonObject): JsonObject {
        val cutoff = retentionCutoffMillis()
        fun keepUpdatedAt(obj: JsonObject): Boolean {
            val updated = obj["updated_at"]?.jsonPrimitive?.contentOrNull
                ?: obj["completed_at"]?.jsonPrimitive?.contentOrNull
                ?: obj["started_at"]?.jsonPrimitive?.contentOrNull
                ?: return true
            val millis = runCatching { java.time.Instant.parse(updated).toEpochMilli() }.getOrNull()
                ?: return true
            return millis >= cutoff
        }
        return buildJsonObject {
            for ((key, value) in root) {
                val obj = value as? JsonObject ?: continue
                if (key == "cursors") {
                    put(key, value)
                    continue
                }
                val kept = buildJsonObject {
                    for ((id, entry) in obj) {
                        val entryObj = entry as? JsonObject ?: continue
                        if (keepUpdatedAt(entryObj)) put(id, entry)
                    }
                }
                put(key, kept)
            }
        }
    }

    private fun messageToJson(message: DiscordRecoveryMessage): JsonObject = buildJsonObject {
        put("message_id", message.messageId)
        message.channelId?.let { put("channel_id", it) }
        message.threadId?.let { put("thread_id", it) }
        message.parentChannelId?.let { put("parent_channel_id", it) }
        message.authorId?.let { put("author_id", it) }
        message.createdAt?.let { put("created_at", it) }
        put("status", message.status)
        put("replied", message.replied)
        put("emoji_ack", message.emojiAck)
        put("outage_response", message.outageResponse)
        message.responseMessageId?.let { put("response_message_id", it) }
        put("attempts", message.attempts)
        message.lastAttemptAt?.let { put("last_attempt_at", it) }
        message.lastError?.let { put("last_error", it) }
        put("updated_at", message.updatedAt)
    }

    private fun jsonToMessage(obj: JsonObject): DiscordRecoveryMessage? {
        val id = obj["message_id"]?.jsonPrimitive?.contentOrNull ?: return null
        return DiscordRecoveryMessage(
            messageId = id,
            channelId = obj["channel_id"]?.jsonPrimitive?.contentOrNull,
            threadId = obj["thread_id"]?.jsonPrimitive?.contentOrNull,
            parentChannelId = obj["parent_channel_id"]?.jsonPrimitive?.contentOrNull,
            authorId = obj["author_id"]?.jsonPrimitive?.contentOrNull,
            createdAt = obj["created_at"]?.jsonPrimitive?.contentOrNull,
            status = obj["status"]?.jsonPrimitive?.contentOrNull ?: "pending",
            replied = obj["replied"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
            emojiAck = obj["emoji_ack"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
            outageResponse = obj["outage_response"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
            responseMessageId = obj["response_message_id"]?.jsonPrimitive?.contentOrNull,
            attempts = obj["attempts"]?.jsonPrimitive?.intOrNull ?: 0,
            lastAttemptAt = obj["last_attempt_at"]?.jsonPrimitive?.contentOrNull,
            lastError = obj["last_error"]?.jsonPrimitive?.contentOrNull,
            updatedAt = obj["updated_at"]?.jsonPrimitive?.contentOrNull ?: ""
        )
    }

    /** Message record karo/update karo. */
    fun recordMessage(message: DiscordRecoveryMessage) {
        synchronized(lock) {
            val root = prune(readRoot())
            val messages = (root["messages"] as? JsonObject) ?: buildJsonObject {}
            val updated = buildJsonObject {
                for ((id, entry) in messages) put(id, entry)
                put(message.messageId, messageToJson(message))
            }
            val newRoot = buildJsonObject {
                for ((key, value) in root) {
                    if (key != "messages") put(key, value)
                }
                put("messages", updated)
            }
            writeRoot(newRoot)
        }
    }

    /** Message padho — null matlab record nahi hai. */
    fun getMessage(messageId: String): DiscordRecoveryMessage? {
        synchronized(lock) {
            val messages = readRoot()["messages"] as? JsonObject ?: return null
            val obj = messages[messageId] as? JsonObject ?: return null
            return jsonToMessage(obj)
        }
    }

    /** Scan shuru karo. */
    fun startScan(scan: DiscordRecoveryScan) {
        synchronized(lock) {
            val root = prune(readRoot())
            val scans = (root["scans"] as? JsonObject) ?: buildJsonObject {}
            val updated = buildJsonObject {
                for ((id, entry) in scans) put(id, entry)
                put(scan.scanId, buildJsonObject {
                    put("scan_id", scan.scanId)
                    put("started_at", scan.startedAt)
                    put("status", scan.status)
                    put("channels", scan.channels.joinToString(","))
                    put("window_seconds", scan.windowSeconds)
                    put("limit_count", scan.limitCount)
                    put("scanned", scan.scanned)
                    put("missed", scan.missed)
                    put("dispatched", scan.dispatched)
                })
            }
            val newRoot = buildJsonObject {
                for ((key, value) in root) {
                    if (key != "scans") put(key, value)
                }
                put("scans", updated)
            }
            writeRoot(newRoot)
        }
    }

    /** Scan khatm karo — counts + status update. */
    fun finishScan(scan: DiscordRecoveryScan) {
        synchronized(lock) {
            val root = readRoot()
            val scans = (root["scans"] as? JsonObject) ?: buildJsonObject {}
            val updated = buildJsonObject {
                for ((id, entry) in scans) {
                    if (id == scan.scanId) {
                        put(id, buildJsonObject {
                            put("scan_id", scan.scanId)
                            put("started_at", scan.startedAt)
                            scan.completedAt?.let { put("completed_at", it) }
                            put("status", scan.status)
                            put("channels", scan.channels.joinToString(","))
                            put("window_seconds", scan.windowSeconds)
                            put("limit_count", scan.limitCount)
                            put("scanned", scan.scanned)
                            put("missed", scan.missed)
                            put("dispatched", scan.dispatched)
                            scan.error?.let { put("error", it) }
                        })
                    } else {
                        put(id, entry)
                    }
                }
            }
            val newRoot = buildJsonObject {
                for ((key, value) in root) {
                    if (key != "scans") put(key, value)
                }
                put("scans", updated)
            }
            writeRoot(newRoot)
        }
    }

    /** Channel cursor padho — backfill kahan tak pahuncha. */
    fun getCursor(channelId: String): String? {
        synchronized(lock) {
            val cursors = readRoot()["cursors"] as? JsonObject ?: return null
            val entry = cursors[channelId] as? JsonObject ?: return null
            return entry["last_message_id"]?.jsonPrimitive?.contentOrNull
        }
    }

    /** Channel cursor likho. */
    fun setCursor(channelId: String, lastMessageId: String) {
        synchronized(lock) {
            val root = readRoot()
            val cursors = (root["cursors"] as? JsonObject) ?: buildJsonObject {}
            val updated = buildJsonObject {
                for ((id, entry) in cursors) put(id, entry)
                put(channelId, buildJsonObject {
                    put("last_message_id", lastMessageId)
                    put("updated_at", java.time.Instant.now().toString())
                })
            }
            val newRoot = buildJsonObject {
                for ((key, value) in root) {
                    if (key != "cursors") put(key, value)
                }
                put("cursors", updated)
            }
            writeRoot(newRoot)
        }
    }

    companion object {
        private const val TAG = "DiscordRecovery"
    }
}
