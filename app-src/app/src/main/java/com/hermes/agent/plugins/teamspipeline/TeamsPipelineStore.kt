package com.hermes.agent.plugins.teamspipeline

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Teams pipeline store — asal `plugins/teams_pipeline/store.py` ka Android roop.
//
// Ek JSON file me 5 buckets (subscriptions, notification_receipts,
// event_timestamps, jobs, sink_records). Har write atomic hai: pehle temp
// file, phir rename — asal Python wali hi chaal. File ka on-disk shape asal
// jaisa rakha hai taaki purane store padhe ja saken.

const val TEAMS_PIPELINE_STORE_FILENAME = "teams_pipeline_store.json"

private val TEAMS_STORE_BUCKETS = listOf(
    "subscriptions", "notification_receipts", "event_timestamps", "jobs", "sink_records",
)

private val teamsStoreJson = Json { ignoreUnknownKeys = true }

/** Store timestamps asal Python ke `datetime.now(UTC).isoformat()` jaise (+00:00 wale). */
internal fun teamsStoreNowIso(): String =
    DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC))

/**
 * Asal `resolve_teams_pipeline_store_path`: explicit path pehle, phir
 * configured path (asal me MSGRAPH_WEBHOOK_STORE_PATH env), warna app home
 * dir me default file. Android par env nahi — configured value settings se
 * aata hai, isliye parameter hai.
 */
fun resolveTeamsPipelineStoreFile(
    explicitPath: String? = null,
    configuredPath: String? = null,
    homeDir: File,
): File {
    val explicit = explicitPath?.trim().orEmpty()
    val configured = configuredPath?.trim().orEmpty()
    return if (explicit.isNotEmpty()) {
        File(explicit)
    } else if (configured.isNotEmpty()) {
        File(configured)
    } else {
        File(homeDir, TEAMS_PIPELINE_STORE_FILENAME)
    }
}

/** Canonical JSON (sorted keys, compact) — receipt key ke sha256 ke liye, asal jaisa. */
internal fun teamsCanonicalJson(element: JsonElement): String {
    val sb = StringBuilder()
    teamsAppendCanonical(element, sb)
    return sb.toString()
}

private fun teamsAppendCanonical(element: JsonElement, sb: StringBuilder) {
    when (element) {
        is JsonNull -> sb.append("null")
        is JsonPrimitive -> {
            if (element.isString) {
                teamsAppendJsonString(element.content, sb)
            } else {
                sb.append(element.content)
            }
        }
        is JsonArray -> {
            sb.append('[')
            element.forEachIndexed { index, item ->
                if (index > 0) sb.append(',')
                teamsAppendCanonical(item, sb)
            }
            sb.append(']')
        }
        is JsonObject -> {
            sb.append('{')
            element.keys.sorted().forEachIndexed { index, key ->
                if (index > 0) sb.append(',')
                teamsAppendJsonString(key, sb)
                sb.append(':')
                teamsAppendCanonical(element.getValue(key), sb)
            }
            sb.append('}')
        }
    }
}

// Python json.dumps ensure_ascii=True jaisa: non-ASCII \uXXXX me badalta hai.
private fun teamsAppendJsonString(value: String, sb: StringBuilder) {
    sb.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> {
                if (ch.code < 0x20 || ch.code > 0x7E) {
                    sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
    }
    sb.append('"')
}

/** Sorted keys ke saath 2-space pretty JSON — asal `json.dump(indent=2, sort_keys=True)` jaisa shape. */
internal fun teamsPrettyJson(element: JsonElement): String {
    val sb = StringBuilder()
    teamsAppendPretty(element, sb, 0)
    return sb.toString()
}

private fun teamsAppendPretty(element: JsonElement, sb: StringBuilder, depth: Int) {
    val indent = "  ".repeat(depth)
    val childIndent = "  ".repeat(depth + 1)
    when (element) {
        is JsonNull -> sb.append("null")
        is JsonPrimitive -> {
            if (element.isString) teamsAppendJsonString(element.content, sb) else sb.append(element.content)
        }
        is JsonArray -> {
            if (element.isEmpty()) {
                sb.append("[]")
            } else {
                sb.append("[\n")
                element.forEachIndexed { index, item ->
                    if (index > 0) sb.append(",\n")
                    sb.append(childIndent)
                    teamsAppendPretty(item, sb, depth + 1)
                }
                sb.append('\n').append(indent).append(']')
            }
        }
        is JsonObject -> {
            if (element.isEmpty()) {
                sb.append("{}")
            } else {
                sb.append("{\n")
                val keys = element.keys.sorted()
                keys.forEachIndexed { index, key ->
                    if (index > 0) sb.append(",\n")
                    sb.append(childIndent)
                    teamsAppendJsonString(key, sb)
                    sb.append(": ")
                    teamsAppendPretty(element.getValue(key), sb, depth + 1)
                }
                sb.append('\n').append(indent).append('}')
            }
        }
    }
}

class TeamsPipelineStore(val file: File) {
    private val mutex = Mutex()
    private val state: MutableMap<String, MutableMap<String, JsonElement>> = mutableMapOf()

    init {
        for (bucket in TEAMS_STORE_BUCKETS) state[bucket] = mutableMapOf()
        load()
    }

    private fun load() {
        if (!file.exists()) return
        val text = file.readText(Charsets.UTF_8).removePrefix("﻿")
        if (text.isBlank()) return
        val data = teamsStoreJson.parseToJsonElement(text)
        if (data !is JsonObject) return
        for (bucket in TEAMS_STORE_BUCKETS) {
            val records = data[bucket] as? JsonObject ?: continue
            state[bucket] = records.toMutableMap()
        }
    }

    private fun persistLocked() {
        file.parentFile?.mkdirs()
        val root = JsonObject(state.mapValues { (_, records) -> JsonObject(records) })
        val tmp = File.createTempFile("teams-pipeline-store", ".tmp", file.parentFile)
        try {
            tmp.writeText(teamsPrettyJson(root), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun listBucket(bucket: String): Map<String, JsonObject> {
        val out = LinkedHashMap<String, JsonObject>()
        for ((key, value) in state.getValue(bucket)) {
            if (value is JsonObject) out[key] = value
        }
        return out
    }

    private fun getBucket(bucket: String, key: String): JsonObject? =
        state.getValue(bucket)[key] as? JsonObject

    private suspend fun upsertBucket(
        bucket: String,
        idField: String,
        key: String,
        payload: JsonObject,
    ): JsonObject = mutex.withLock {
        val existing = state.getValue(bucket)[key] as? JsonObject
        val merged = LinkedHashMap<String, JsonElement>()
        existing?.let { merged.putAll(it) }
        merged.putAll(payload)
        merged[idField] = JsonPrimitive(key)
        val existingCreated = (existing?.get("created_at") as? JsonPrimitive)?.contentOrNull
        merged["created_at"] = JsonPrimitive(
            if (!existingCreated.isNullOrEmpty()) existingCreated else teamsStoreNowIso(),
        )
        merged["updated_at"] = JsonPrimitive(teamsStoreNowIso())
        val record = JsonObject(merged)
        state.getValue(bucket)[key] = record
        persistLocked()
        record
    }

    suspend fun listSubscriptions(): Map<String, JsonObject> = mutex.withLock { listBucket("subscriptions") }

    suspend fun getSubscription(subscriptionId: String): JsonObject? =
        mutex.withLock { getBucket("subscriptions", subscriptionId) }

    suspend fun upsertSubscription(subscriptionId: String, payload: JsonObject): JsonObject =
        upsertBucket("subscriptions", "subscription_id", subscriptionId, payload)

    suspend fun listJobs(): Map<String, JsonObject> = mutex.withLock { listBucket("jobs") }

    suspend fun getJob(jobId: String): JsonObject? = mutex.withLock { getBucket("jobs", jobId) }

    suspend fun upsertJob(jobId: String, payload: JsonObject): JsonObject =
        upsertBucket("jobs", "job_id", jobId, payload)

    suspend fun getSinkRecord(sinkKey: String): JsonObject? =
        mutex.withLock { getBucket("sink_records", sinkKey) }

    suspend fun upsertSinkRecord(sinkKey: String, payload: JsonObject): JsonObject =
        upsertBucket("sink_records", "sink_key", sinkKey, payload)

    suspend fun deleteSubscription(subscriptionId: String): Boolean = mutex.withLock {
        if (state.getValue("subscriptions").remove(subscriptionId) == null) {
            false
        } else {
            persistLocked()
            true
        }
    }

    /**
     * Receipt ek hi baar record hota hai; key pehle se ho toh false
     * (duplicate delivery). Asal `record_notification_receipt`.
     */
    suspend fun recordNotificationReceipt(
        receiptKey: String,
        payload: JsonObject? = null,
        receivedAt: String? = null,
    ): Boolean = mutex.withLock {
        val receipts = state.getValue("notification_receipts")
        if (receipts.containsKey(receiptKey)) return@withLock false
        val record = mutableMapOf<String, JsonElement>(
            "received_at" to JsonPrimitive(receivedAt ?: teamsStoreNowIso()),
        )
        record["payload"] = payload ?: JsonNull
        receipts[receiptKey] = JsonObject(record)
        persistLocked()
        true
    }

    suspend fun stats(): Map<String, Int> = mutex.withLock {
        TEAMS_STORE_BUCKETS.associateWith { bucket -> state.getValue(bucket).size }
    }

    companion object {
        /** Asal `build_notification_receipt_key`: id ho toh `id:...`, warna canonical JSON ka sha256. */
        fun buildNotificationReceiptKey(notification: JsonObject): String {
            val explicitId = notification["id"]
            if (explicitId.teamsTruthy()) {
                return "id:${(explicitId as? JsonPrimitive)?.contentOrNull ?: explicitId}"
            }
            val canonical = teamsCanonicalJson(notification)
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            return "sha256:" + digest.joinToString("") { "%02x".format(it) }
        }
    }
}
