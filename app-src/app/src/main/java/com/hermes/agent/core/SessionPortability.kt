package com.hermes.agent.core

import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Session export/import — §2 (PARITY_LIST line 98).
 *
 * Asal roop: Hermes ke `hermes_state_portability.py`
 * (`SessionPortabilityMixin.export_session` / `export_all` /
 * `import_sessions`) ka Android roop.
 *
 * Format: ek JSON object — `{"format_version": 1, "sessions": [...]}`,
 * har session flat fields + `messages` + `timings` (pehla/aakhri
 * message ka waqt, span). Import seedha list (`[...]`) bhi leta hai.
 * Export/import sirf strings se hota hai — file likhna/share karna
 * caller ka kaam hai (API server / UI).
 *
 * Asal niyam (hu-ba-hu):
 * - Export me `include_inactive=true` ho toh rewind se hataye rows
 *   bhi aate hain (`active` flag samet) — warna sirf live history.
 * - Import: pehle se maujood id skip hoti hai; parent sirf tab
 *   judta hai jab parent DB me ho ya isi payload me ho, warna
 *   session detach ho jata hai (cycle bhi detach karta hai).
 * - Validation fail ho toh kuch import nahi hota (errors list me).
 * - Message ki row id DB-local hai — import nayi id deta hai;
 *   export me `id` sirf jaankari ke liye hai.
 *
 * Android roop ki seemayein (saaf likhi hui):
 * - Compression lineage / segments (asal `export_session_lineage`)
 *   yaha nahi hain — native app me compression lineage ka
 *   alag segment nahi banta; `export_all` se poori lineage
 *   ek saath nikalti hai.
 * - `last_activity_*` fields native sessions me hain hi nahi,
 *   isliye import-reset wala niyam lagu nahi hota.
 * - Counts (`messageCount` / `toolCallCount`) payload se nahi,
 *   import kiye gaye live messages se dobara gin kar lagte hain
 *   (hamesha stored rows se milte hain).
 */
class SessionPortability(private val dao: SessionDao, private val db: SessionDB? = null) {

    /** CJK-bigram index sync (Fts5CjkSync) — import ki rows bhi index me jati hain. */
    private val cjkSync: Fts5CjkSync by lazy { Fts5CjkSync(db?.cjkSyncDb()) }

    data class ImportResult(
        val ok: Boolean,
        val imported: Int = 0,
        val skipped: Int = 0,
        val detached: Int = 0,
        val importedIds: List<String> = emptyList(),
        val skippedIds: List<String> = emptyList(),
        val errors: List<String> = emptyList()
    )

    companion object {
        const val FORMAT_VERSION = 1
        const val MAX_IMPORT_SESSIONS = 1000
    }

    private val json = Json { ignoreUnknownKeys = true }

    // -- Export -----------------------------------------------------

    /** Ek session export karo (JSON text) — na mile toh null. */
    suspend fun exportSession(sessionId: String, includeInactive: Boolean = false): String? {
        val session = dao.getSession(sessionId) ?: return null
        val messages = if (includeInactive) {
            dao.getMessagesIncludingInactive(sessionId)
        } else {
            dao.getMessages(sessionId)
        }
        return json.encodeToString(
            JsonObject.serializer(), exportSessionObject(session, messages)
        )
    }

    /** Saare sessions export karo (JSON array text); `source` ho toh filter. */
    suspend fun exportAll(source: String? = null): String {
        val sessions = if (source.isNullOrBlank()) {
            dao.listSessions(100000)
        } else {
            dao.listSessionsBySource(source, 100000)
        }
        val objects = sessions.map { session ->
            exportSessionObject(session, dao.getMessages(session.id))
        }
        return json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("format_version", FORMAT_VERSION)
                putJsonArray("sessions") { for (o in objects) add(o) }
            }
        )
    }

    private fun exportSessionObject(session: SessionEntity, messages: List<MessageEntity>): JsonObject =
        buildJsonObject {
            put("format_version", FORMAT_VERSION)
            put("id", session.id)
            put("source", session.source)
            session.title?.let { put("title", it) }
            session.systemPromptHash?.let { put("system_prompt_hash", it) }
            session.parentSessionId?.let { put("parent_session_id", it) }
            put("started_at", session.startedAt)
            session.endedAt?.let { put("ended_at", it) }
            session.endReason?.let { put("end_reason", it) }
            put("message_count", session.messageCount)
            put("tool_call_count", session.toolCallCount)
            put("input_tokens", session.inputTokens)
            put("output_tokens", session.outputTokens)
            put("cache_read_tokens", session.cacheReadTokens)
            put("cache_write_tokens", session.cacheWriteTokens)
            put("reasoning_tokens", session.reasoningTokens)
            put("metadata", parseOrRaw(session.metadataJson))
            put("rewind_count", session.rewindCount)
            putJsonArray("messages") {
                for (m in messages) add(exportMessageObject(m))
            }
            put("timings", exportTimings(messages))
        }

    private fun exportMessageObject(m: MessageEntity): JsonObject = buildJsonObject {
        put("id", m.id)
        put("role", m.role)
        m.content?.let { put("content", it) }
        m.toolCallId?.let { put("tool_call_id", it) }
        m.toolCalls?.let { put("tool_calls", parseOrRaw(it)) }
        m.toolName?.let { put("tool_name", it) }
        put("timestamp", m.timestamp)
        put("token_count", m.tokenCount)
        m.reasoning?.let { put("reasoning", it) }
        put("metadata", parseOrRaw(m.metadataJson))
        put("active", m.active)
    }

    /** Timings — pehla/aakhri message, span (asal `_export_timings` ka saar). */
    private fun exportTimings(messages: List<MessageEntity>): JsonObject {
        val stamps = messages.map { it.timestamp }
        val first = stamps.minOrNull()
        val last = stamps.maxOrNull()
        return buildJsonObject {
            put("message_count", messages.size)
            first?.let { put("first_message_at", it) }
            last?.let { put("last_message_at", it) }
            if (first != null && last != null) put("span_seconds", last - first)
        }
    }

    private fun parseOrRaw(raw: String): JsonElement = try {
        json.parseToJsonElement(raw)
    } catch (e: Exception) {
        JsonPrimitive(raw)
    }

    // -- Import -----------------------------------------------------

    /**
     * Sessions import karo (export wala JSON text). Validation fail
     * ho toh `ok=false` + errors, kuch import nahi hota.
     */
    suspend fun importSessions(jsonText: String): ImportResult {
        val root = try {
            json.parseToJsonElement(jsonText)
        } catch (e: Exception) {
            return ImportResult(ok = false, errors = listOf("sessions: galat JSON — ${e.message}"))
        }
        val sessionArray: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> root["sessions"] as? JsonArray
                ?: return ImportResult(ok = false, errors = listOf("sessions: 'sessions' array nahi mila"))
            else -> return ImportResult(ok = false, errors = listOf("sessions: list ya object hona chahiye"))
        }
        if (sessionArray.size > MAX_IMPORT_SESSIONS) {
            return ImportResult(
                ok = false,
                errors = listOf("sessions: zyada se zyada $MAX_IMPORT_SESSIONS entries")
            )
        }
        val normalized = mutableListOf<NormalizedSession>()
        val errors = mutableListOf<String>()
        for ((index, element) in sessionArray.withIndex()) {
            normalizeSession(element, index, normalized, errors)
        }
        if (errors.isNotEmpty()) {
            return ImportResult(ok = false, errors = errors)
        }
        val run = suspend {
            cjkSync.ensureSchemaOnce()
            val importedIds = mutableListOf<String>()
            val skippedIds = mutableListOf<String>()
            val parentUpdates = mutableListOf<Pair<String, String>>()
            for (item in normalized) {
                if (dao.getSession(item.session.id) != null) {
                    skippedIds.add(item.session.id)
                    continue
                }
                dao.insertSession(item.session.copy(parentSessionId = null))
                for (m in item.messages) {
                    val rowId = dao.insertMessage(m.copy(id = 0, sessionId = item.session.id))
                    cjkSync.onMessageInserted(
                        CjkMessageRow(rowId, m.role, m.content, m.toolName, m.toolCalls)
                    )
                }
                val live = dao.getMessages(item.session.id)
                dao.setCounts(
                    item.session.id,
                    live.size,
                    live.sumOf { countToolCalls(it.toolCalls) }
                )
                item.session.parentSessionId
                    ?.takeIf { it.isNotBlank() }
                    ?.let { parentUpdates.add(item.session.id to it) }
                importedIds.add(item.session.id)
            }
            val detached = attachImportParents(parentUpdates)
            ImportResult(
                ok = true,
                imported = importedIds.size,
                skipped = skippedIds.size,
                detached = detached,
                importedIds = importedIds,
                skippedIds = skippedIds
            )
        }
        return if (db != null) db.withTransaction { run() } else run()
    }

    /**
     * Import kiye gaye sessions ke parents jodo — parent DB me ho
     * ya isi payload me aaya ho, khud ka parent na ho, cycle na ho;
     * warna detach (parent null rehta hai).
     */
    private suspend fun attachImportParents(parentUpdates: List<Pair<String, String>>): Int {
        var detached = 0
        for ((childId, parentId) in parentUpdates) {
            if (parentId == childId || dao.getSession(parentId) == null || wouldCreateCycle(childId, parentId)) {
                detached++
                continue
            }
            if (dao.getSession(childId) == null) continue
            dao.updateParentSessionId(childId, parentId)
        }
        return detached
    }

    private suspend fun wouldCreateCycle(childId: String, parentId: String): Boolean {
        var current: String? = parentId
        var steps = 0
        while (current != null && steps < 100) {
            if (current == childId) return true
            current = dao.getSession(current)?.parentSessionId
            steps++
        }
        return false
    }

    private fun countToolCalls(toolCallsJson: String?): Int {
        if (toolCallsJson.isNullOrBlank()) return 0
        return try {
            val parsed = json.parseToJsonElement(toolCallsJson)
            if (parsed is JsonArray) parsed.size else 0
        } catch (e: Exception) {
            0
        }
    }

    // -- Validation / normalization (asal `_validate_import_payload` ka saar) --

    private data class NormalizedSession(val session: SessionEntity, val messages: List<MessageEntity>)

    private fun normalizeSession(
        element: JsonElement,
        index: Int,
        out: MutableList<NormalizedSession>,
        errors: MutableList<String>
    ) {
        val path = "sessions[$index]"
        val obj = element as? JsonObject
        if (obj == null) {
            errors.add("$path: session object hona chahiye")
            return
        }
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isBlank()) {
            errors.add("$path.id: khaali nahi ho sakta")
            return
        }
        val messagesElement = obj["messages"]
        if (messagesElement != null && messagesElement !is JsonArray) {
            errors.add("$path.messages: array hona chahiye")
            return
        }
        val messages = mutableListOf<MessageEntity>()
        var badMessage = false
        for ((msgIndex, msgElement) in (messagesElement as? JsonArray ?: JsonArray(emptyList())).withIndex()) {
            val msgPath = "$path.messages[$msgIndex]"
            val msgObj = msgElement as? JsonObject
            if (msgObj == null) {
                errors.add("$msgPath: message object hona chahiye")
                badMessage = true
                continue
            }
            val role = msgObj["role"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (role.isBlank()) {
                errors.add("$msgPath.role: khaali nahi ho sakta")
                badMessage = true
                continue
            }
            val content = when (val c = msgObj["content"]) {
                null, is JsonNull -> null
                is JsonPrimitive -> c.contentOrNull
                else -> json.encodeToString(JsonElement.serializer(), c)
            }
            val toolCalls = when (val tc = msgObj["tool_calls"]) {
                null, is JsonNull -> null
                is JsonPrimitive -> tc.contentOrNull
                else -> json.encodeToString(JsonElement.serializer(), tc)
            }
            val metadata = when (val md = msgObj["metadata"]) {
                null, is JsonNull -> "{}"
                is JsonPrimitive -> md.contentOrNull ?: "{}"
                else -> json.encodeToString(JsonElement.serializer(), md)
            }
            val active = msgObj["active"]?.jsonPrimitive?.intOrNull ?: 1
            messages.add(
                MessageEntity(
                    sessionId = id,
                    role = role,
                    content = content,
                    toolCallId = msgObj["tool_call_id"]?.jsonPrimitive?.contentOrNull,
                    toolCalls = toolCalls,
                    toolName = msgObj["tool_name"]?.jsonPrimitive?.contentOrNull,
                    timestamp = msgObj["timestamp"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    tokenCount = msgObj["token_count"]?.jsonPrimitive?.intOrNull ?: 0,
                    reasoning = msgObj["reasoning"]?.jsonPrimitive?.contentOrNull,
                    metadataJson = metadata,
                    active = if (active == 0) 0 else 1
                )
            )
        }
        if (badMessage) return
        val startedAt = obj["started_at"]?.jsonPrimitive?.doubleOrNull
            ?: obj["startedAt"]?.jsonPrimitive?.doubleOrNull
            ?: (System.currentTimeMillis() / 1000.0)
        val metadata = when (val md = obj["metadata"]) {
            null, is JsonNull -> "{}"
            is JsonPrimitive -> md.contentOrNull ?: "{}"
            else -> json.encodeToString(JsonElement.serializer(), md)
        }
        out.add(
            NormalizedSession(
                session = SessionEntity(
                    id = id,
                    source = obj["source"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() } ?: "imported",
                    title = obj["title"]?.jsonPrimitive?.contentOrNull,
                    systemPromptHash = obj["system_prompt_hash"]?.jsonPrimitive?.contentOrNull
                        ?: obj["systemPromptHash"]?.jsonPrimitive?.contentOrNull,
                    parentSessionId = obj["parent_session_id"]?.jsonPrimitive?.contentOrNull
                        ?: obj["parentSessionId"]?.jsonPrimitive?.contentOrNull,
                    startedAt = startedAt,
                    endedAt = obj["ended_at"]?.jsonPrimitive?.doubleOrNull
                        ?: obj["endedAt"]?.jsonPrimitive?.doubleOrNull,
                    endReason = obj["end_reason"]?.jsonPrimitive?.contentOrNull
                        ?: obj["endReason"]?.jsonPrimitive?.contentOrNull,
                    messageCount = messages.count { it.active == 1 },
                    toolCallCount = messages.filter { it.active == 1 }.sumOf { countToolCalls(it.toolCalls) },
                    inputTokens = obj["input_tokens"]?.jsonPrimitive?.longOrNull
                        ?: obj["inputTokens"]?.jsonPrimitive?.longOrNull ?: 0,
                    outputTokens = obj["output_tokens"]?.jsonPrimitive?.longOrNull
                        ?: obj["outputTokens"]?.jsonPrimitive?.longOrNull ?: 0,
                    cacheReadTokens = obj["cache_read_tokens"]?.jsonPrimitive?.longOrNull ?: 0,
                    cacheWriteTokens = obj["cache_write_tokens"]?.jsonPrimitive?.longOrNull ?: 0,
                    reasoningTokens = obj["reasoning_tokens"]?.jsonPrimitive?.longOrNull ?: 0,
                    metadataJson = metadata,
                    rewindCount = obj["rewind_count"]?.jsonPrimitive?.intOrNull ?: 0
                ),
                messages = messages
            )
        )
    }
}
