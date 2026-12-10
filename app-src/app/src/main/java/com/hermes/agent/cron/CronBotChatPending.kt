package com.hermes.agent.cron

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Bot Chat deferred delivery — PARITY_LIST §10.
 *
 * Asal roop: `cron/bot_chat_delivery.py` — kabhi shuru na hue cron
 * outputs ko unsupported Bot Chat owners ke peeche defer karo. Sirf
 * pending requests eligible hain: ek persisted claim kabhi expire
 * nahi hota. Ek kharab receipt kabhi peers ko block nahi karti.
 *
 * Android roop: records `cron/bot_chat_pending/<key>.json` me hain
 * (0600, atomic write: temp file + rename). Status: queued /
 * claimed / settled / suppressed / transferred / ambiguous.
 * Drain [CronBotChatPendingStore.drain] se hota hai — caller
 * [CronDeliveryRunner] ka bot-chat lane bulata hai.
 *
 * [defer] ka niyam (asal jaisa): wahi id dobara aaye toh content/home/
 * for_failure milne chahiye, warna galti. `suppressed` + status queued
 * ho toh record suppressed ho jata hai.
 */
data class BotChatPendingRecord(
    val id: String,
    val status: String,
    val jobJson: String,
    val content: String,
    val profile: String,
    val home: String,
    val sequence: Int,
    val forFailure: Boolean = false,
    val degraded: Boolean = false,
    val error: String? = null
)

class CronBotChatPendingStore(private val rootDir: File) {
    private val lock = Any()

    /** Exact-id read — JSON object na ho toh fail closed (koi overwrite nahi). */
    fun readPending(key: String): BotChatPendingRecord? {
        val file = File(rootDir, "$key.json")
        if (!file.isFile) return null
        val obj = try {
            Json.parseToJsonElement(file.readText()).jsonObject
        } catch (e: Exception) {
            throw IllegalStateException("deferred Bot Chat receipt $key is not a JSON object (${e::class.simpleName})")
        }
        return recordFromJson(key, obj)
    }

    /** Saare records (kharab wale evidence ke roop me chhod diye jate hain, kabhi replay nahi). */
    fun records(): List<Pair<File, BotChatPendingRecord>> {
        if (!rootDir.isDirectory) return emptyList()
        val out = mutableListOf<Pair<File, BotChatPendingRecord>>()
        for (file in rootDir.listFiles().orEmpty().filter { it.name.endsWith(".json") }) {
            try {
                val obj = Json.parseToJsonElement(file.readText()).jsonObject
                out.add(file to recordFromJson(file.nameWithoutExtension, obj))
            } catch (e: Exception) {
                continue
            }
        }
        return out
    }

    /**
     * Defer karo — asal `defer`. Record pehle se ho toh wahi lautta hai
     * (content/home/for_failure milne chahiye). Naya record: sequence =
     * max + 1, status queued (suppressed=true ho toh suppressed).
     */
    fun defer(
        key: String,
        jobJson: String,
        content: String,
        profile: String,
        home: String,
        forFailure: Boolean = false,
        suppressed: Boolean = false,
        degraded: Boolean = false
    ): BotChatPendingRecord = synchronized(lock) {
        rootDir.mkdirs()
        val existing = try {
            readPending(key)
        } catch (e: Exception) {
            null
        }
        if (existing != null) {
            if (existing.content != content || existing.home != home ||
                existing.forFailure != forFailure
            ) {
                throw IllegalArgumentException("delivery id already belongs to a different payload")
            }
            if (suppressed && existing.status == "queued") {
                val updated = existing.copy(status = "suppressed", error = null)
                writeRecord(key, updated)
                return updated
            }
            return existing
        }
        val sequence = (records().maxOfOrNull { it.second.sequence } ?: 0) + 1
        val record = BotChatPendingRecord(
            id = key,
            status = if (suppressed) "suppressed" else "queued",
            jobJson = jobJson,
            content = content,
            profile = profile,
            home = home,
            sequence = sequence,
            forFailure = forFailure,
            degraded = degraded
        )
        writeRecord(key, record)
        return record
    }

    /** Record update karo (status/error badalna) — atomic write. */
    fun updateRecord(record: BotChatPendingRecord) = synchronized(lock) {
        writeRecord(record.id, record)
    }

    /**
     * Pending records drain karo — asal `_drain`. Har record: claim
     * (status=claimed likho), phir [deliver] bulayo (bot-chat lane —
     * error string ya null). Claim ke baad ki uncertainty status me
     * rehti hai; ek failed attempt peers ko nahi rokta.
     */
    fun drain(
        deliver: (record: BotChatPendingRecord) -> String?,
        warningNotificationsEnabled: (profileHome: String) -> Boolean = { true }
    ) {
        val sorted = synchronized(lock) {
            records().sortedBy { it.second.sequence }
        }
        for ((_, record) in sorted) {
            val current = try {
                readPending(record.id)
            } catch (e: Exception) {
                continue
            } ?: continue
            if (current.status != "queued") continue
            if (current.forFailure && !warningNotificationsEnabled(current.home)) {
                updateRecord(current.copy(status = "suppressed", error = null))
                continue
            }
            updateRecord(current.copy(status = "claimed"))
            val error = try {
                deliver(current)
            } catch (e: Exception) {
                "${e::class.simpleName}: ${e.message}"
            }
            val final = readPending(record.id) ?: current
            val status = when {
                error == null -> "settled"
                else -> "ambiguous"
            }
            updateRecord(final.copy(status = status, error = error))
        }
    }

    private fun writeRecord(key: String, record: BotChatPendingRecord) {
        rootDir.mkdirs()
        val obj = buildJsonObject {
            put("id", record.id)
            put("status", record.status)
            put("job", record.jobJson)
            put("content", record.content)
            put("profile", record.profile)
            put("home", record.home)
            put("sequence", record.sequence)
            if (record.forFailure) put("for_failure", true)
            if (record.degraded) put("degraded", true)
            if (record.error != null) put("error", record.error)
        }
        val target = File(rootDir, "$key.json")
        val tmp = File(rootDir, "$key.json.tmp.${Thread.currentThread().id}")
        tmp.writeText(Json.encodeToString(JsonObject.serializer(), obj))
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        try {
            target.setReadable(false, false)
            target.setReadable(true, true)
            target.setWritable(false, false)
            target.setWritable(true, true)
        } catch (e: Exception) {
        }
    }

    private fun recordFromJson(key: String, obj: JsonObject): BotChatPendingRecord {
        fun str(name: String): String? = obj[name]?.jsonPrimitive?.contentOrNull
        return BotChatPendingRecord(
            id = str("id") ?: key,
            status = str("status") ?: "queued",
            jobJson = str("job") ?: "{}",
            content = str("content") ?: "",
            profile = str("profile") ?: "",
            home = str("home") ?: "",
            sequence = obj["sequence"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            forFailure = obj["for_failure"]?.jsonPrimitive?.contentOrNull == "true",
            degraded = obj["degraded"]?.jsonPrimitive?.contentOrNull == "true",
            error = str("error")
        )
    }
}
