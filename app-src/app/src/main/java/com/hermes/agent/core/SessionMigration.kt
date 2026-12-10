package com.hermes.agent.core

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Purane (Python wale) sessions ka migration — §2 (PARITY_LIST line 101).
 *
 * Kaam: Python Hermes ke `state.db` (SQLite, `hermes_state_*` wala
 * schema) ko padh kar uske sessions + messages is app ke Room store
 * me laana, taaki purani baatein naye app me bhi dikhein.
 *
 * Source schema (asal `hermes_state_common.py` ka SCHEMA_SQL):
 * `sessions` / `messages` / `system_prompts` / `session_model_usage`
 * tables. App ke schema (FINAL_PLAN §3c wala saaf roop) me sirf core
 * columns hain — production ke extra fields (model, title_source,
 * origin, billing, gateway pehchan aadi) session/message ke
 * `metadataJson` me sambhal kar rakhe jate hain, taaki kuch khoye
 * nahi. Purane DB versions me kuch columns na bhi ho sakte hain —
 * isliye har column maujoodgi dekh kar padha jata hai (SELECT * +
 * naam se index), ghayab column ka default lagta hai.
 *
 * Pakke niyam:
 * - Source file SIRF padhi jati hai, kabhi likhi nahi jati.
 *   `scratchDir` mile toh pehle source ki copy (saath me `-wal` /
 *   `-shm` sidecar files bhi, agar hon) scratch me banti hai aur
 *   wahi khulti hai — asal file ko haath hi nahi lagta, aur WAL
 *   wala DB bhi surakshit padha jata hai. `scratchDir` na mile toh
 *   source seedha `OPEN_READONLY` se khulta hai.
 * - Idempotent: jo session id app DB me pehle se hai, woh skip
 *   hoti hai (uske messages/usage bhi nahi chhute). Dobara chalane
 *   par kuch duplicate nahi banta.
 * - Room schema version 1 hi rehta hai — koi table/column badlav
 *   nahi; sirf maujood DAO se insert hota hai.
 * - Parent sirf tab judta hai jab woh app DB me ho ya isi
 *   migration me aaya ho; khud ka parent / cycle wale detach
 *   (parent null) rehte hain — `SessionPortability` wala hi niyam.
 * - `state_meta` import NAHI hoti: usme Python ke andarooni
 *   FTS/maintenance keys hain jo app ke apne state se takra
 *   sakte hain.
 * - Counts (`messageCount` / `toolCallCount`) payload par bharosa
 *   karke nahi, import hue live messages se dobara gin kar lagte
 *   hain (portability wala niyam). Token totals session row ke
 *   apne rehte hain (woh turn-star ke jod hain, messages se
 *   dobara nahi gin sakte).
 */
class SessionMigration(private val dao: SessionDao, private val db: SessionDB? = null) {

    /** CJK-bigram index sync (Fts5CjkSync) — migrate ki rows bhi index me jati hain. */
    private val cjkSync: Fts5CjkSync by lazy { Fts5CjkSync(db?.cjkSyncDb()) }

    data class MigrationResult(
        val ok: Boolean,
        /** Source me mili kul session rows. */
        val sessionsFound: Int = 0,
        val sessionsImported: Int = 0,
        /** Pehle se maujood id wale (idempotent skip). */
        val sessionsSkipped: Int = 0,
        val messagesImported: Int = 0,
        /** Role khaali jaise kharab rows jo chhod diye gaye. */
        val messagesSkipped: Int = 0,
        /** Source se padh kar app me daale gaye system prompts. */
        val promptsImported: Int = 0,
        /** Hash tha par prompt text kahin nahi mila — hash gira diya. */
        val promptRefsDropped: Int = 0,
        /** Parent na jud paya (maujood nahi / khud / cycle). */
        val detachedParents: Int = 0,
        val usageRowsImported: Int = 0,
        val errors: List<String> = emptyList()
    )

    private class Counters {
        var sessionsFound = 0
        var sessionsImported = 0
        var sessionsSkipped = 0
        var messagesImported = 0
        var messagesSkipped = 0
        var promptsImported = 0
        var promptRefsDropped = 0
        var detachedParents = 0
        var usageRowsImported = 0
        val errors = mutableListOf<String>()

        fun noteError(message: String) {
            if (errors.size < MAX_ERRORS) errors.add(message)
        }

        fun toResult(ok: Boolean): MigrationResult = MigrationResult(
            ok = ok,
            sessionsFound = sessionsFound,
            sessionsImported = sessionsImported,
            sessionsSkipped = sessionsSkipped,
            messagesImported = messagesImported,
            messagesSkipped = messagesSkipped,
            promptsImported = promptsImported,
            promptRefsDropped = promptRefsDropped,
            detachedParents = detachedParents,
            usageRowsImported = usageRowsImported,
            errors = errors.toList()
        )
    }

    companion object {
        private const val MAX_ERRORS = 50
        private const val SCRATCH_DIR_NAME = "python-session-migration"
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Python `state.db` file se migration chalao.
     *
     * [sourceFile] — purana SQLite DB (aam taur par `state.db`).
     * [scratchDir] — mile toh source ki copy yaha banti hai aur
     * wahi khulti hai (asal file bilkul nahi chhooti); na mile toh
     * source seedha read-only khulta hai.
     *
     * Fatal galti (file nahi, DB nahi khula, `sessions`/`messages`
     * table nahi) par `ok=false` aur kuch import nahi hota. Ek
     * session ki galti baaki ko nahi rokti — woh `errors` me aati
     * hai.
     */
    suspend fun migrateFromPythonDb(sourceFile: File, scratchDir: File? = null): MigrationResult {
        if (!sourceFile.isFile) {
            return MigrationResult(
                ok = false,
                errors = listOf("migration: source file nahi mili — ${sourceFile.path}")
            )
        }
        val counters = Counters()
        var scratchCopyDir: File? = null
        var sourceDb: SQLiteDatabase? = null
        try {
            val openTarget: File = if (scratchDir != null) {
                val dir = File(scratchDir, SCRATCH_DIR_NAME)
                dir.mkdirs()
                scratchCopyDir = dir
                val copy = File(dir, sourceFile.name)
                sourceFile.copyTo(copy, overwrite = true)
                // WAL wale DB ki taaza rows -wal me hoti hain —
                // sidecar files bhi saath copy karo, warna purani
                // halat padhi jayegi.
                for (suffix in listOf("-wal", "-shm")) {
                    val sidecar = File(sourceFile.path + suffix)
                    if (sidecar.isFile) {
                        sidecar.copyTo(File(dir, sourceFile.name + suffix), overwrite = true)
                    }
                }
                copy
            } else {
                sourceFile
            }
            val opened = SQLiteDatabase.openDatabase(
                openTarget.path, null, SQLiteDatabase.OPEN_READONLY
            )
            sourceDb = opened
            if (!tableExists(opened, "sessions") || !tableExists(opened, "messages")) {
                counters.noteError("migration: source me 'sessions'/'messages' table nahi — yeh Hermes state.db nahi lagta")
                return counters.toResult(ok = false)
            }
            val hasPrompts = tableExists(opened, "system_prompts")
            val hasUsage = tableExists(opened, "session_model_usage")
            val run = suspend { runImport(opened, hasPrompts, hasUsage, counters) }
            if (db != null) db.withTransaction { run() } else run()
            return counters.toResult(ok = true)
        } catch (e: Exception) {
            counters.noteError("migration: ${e.message ?: e.javaClass.simpleName}")
            return counters.toResult(ok = false)
        } finally {
            try {
                sourceDb?.close()
            } catch (e: Exception) {
                // Band karne ki galti migration ka natija nahi badalti.
            }
            if (scratchCopyDir != null) {
                try {
                    scratchCopyDir.deleteRecursively()
                } catch (e: Exception) {
                    // Scratch saaf na ho toh bhi kaam ho gaya.
                }
            }
        }
    }

    // -- Import ka asal kaam -----------------------------------------

    private suspend fun runImport(
        source: SQLiteDatabase,
        hasPrompts: Boolean,
        hasUsage: Boolean,
        counters: Counters
    ) {
        // Pehle system prompts — sessions ki FK in par tiki hai,
        // isliye session se pehle inka app DB me hona zaroori hai.
        val knownPromptHashes = mutableSetOf<String>()
        if (hasPrompts) {
            importSystemPrompts(source, knownPromptHashes, counters)
        }
        val parentCandidates = mutableListOf<Pair<String, String>>()
        source.rawQuery("SELECT * FROM sessions ORDER BY started_at ASC, id ASC", null).use { cursor ->
            val row = Row(cursor)
            while (cursor.moveToNext()) {
                counters.sessionsFound++
                try {
                    importSession(source, row, hasUsage, knownPromptHashes, parentCandidates, counters)
                } catch (e: Exception) {
                    counters.noteError("session: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
        counters.detachedParents += attachParents(parentCandidates)
    }

    private suspend fun importSystemPrompts(
        source: SQLiteDatabase,
        knownHashes: MutableSet<String>,
        counters: Counters
    ) {
        source.rawQuery("SELECT * FROM system_prompts", null).use { cursor ->
            val row = Row(cursor)
            while (cursor.moveToNext()) {
                val hash = row.text("hash")?.trim()
                val prompt = row.text("prompt")
                if (hash.isNullOrBlank() || prompt == null) continue
                // INSERT IGNORE — pehle se ho toh no-op.
                dao.insertSystemPrompt(SystemPromptEntity(hash = hash, prompt = prompt, createdAt = 0.0))
                knownHashes.add(hash)
                counters.promptsImported++
            }
        }
    }

    private suspend fun importSession(
        source: SQLiteDatabase,
        row: Row,
        hasUsage: Boolean,
        knownPromptHashes: MutableSet<String>,
        parentCandidates: MutableList<Pair<String, String>>,
        counters: Counters
    ) {
        val id = row.text("id")?.trim()
        if (id.isNullOrBlank()) {
            counters.noteError("session: ek row ki id khaali thi — chhod di")
            return
        }
        if (dao.getSession(id) != null) {
            counters.sessionsSkipped++
            return
        }
        // Messages pehle padho — started_at ka fallback aur
        // counts inhi se bante hain; session insert ke baad
        // aadha-adhura data nahi aata.
        val messages = mutableListOf<MessageEntity>()
        source.rawQuery(
            "SELECT * FROM messages WHERE session_id = ? ORDER BY id ASC",
            arrayOf(id)
        ).use { cursor ->
            val msgRow = Row(cursor)
            while (cursor.moveToNext()) {
                val message = readMessage(msgRow, id, counters)
                if (message != null) messages.add(message)
            }
        }
        val startedAtRaw = row.real("started_at")
        val startedAt: Double = if (startedAtRaw != null && startedAtRaw > 0.0) {
            startedAtRaw
        } else {
            messages.firstOrNull()?.timestamp ?: (System.currentTimeMillis() / 1000.0)
        }
        val promptHash = resolvePromptHash(row, startedAt, knownPromptHashes, counters)
        val session = SessionEntity(
            id = id,
            source = row.text("source")?.takeIf { it.isNotBlank() } ?: "imported",
            title = row.text("title"),
            systemPromptHash = promptHash,
            parentSessionId = null,
            startedAt = startedAt,
            endedAt = row.real("ended_at"),
            endReason = row.text("end_reason"),
            messageCount = 0,
            toolCallCount = 0,
            inputTokens = row.long("input_tokens") ?: 0L,
            outputTokens = row.long("output_tokens") ?: 0L,
            cacheReadTokens = row.long("cache_read_tokens") ?: 0L,
            cacheWriteTokens = row.long("cache_write_tokens") ?: 0L,
            reasoningTokens = row.long("reasoning_tokens") ?: 0L,
            metadataJson = sessionMetadataJson(row),
            rewindCount = (row.long("rewind_count") ?: 0L).toIntClamped()
        )
        dao.insertSession(session)
        cjkSync.ensureSchemaOnce()
        for (message in messages) {
            val rowId = dao.insertMessage(message)
            cjkSync.onMessageInserted(
                CjkMessageRow(rowId, message.role, message.content, message.toolName, message.toolCalls)
            )
            counters.messagesImported++
        }
        val live = messages.filter { it.active == 1 }
        dao.setCounts(id, live.size, live.sumOf { countToolCalls(it.toolCalls) })
        if (hasUsage) {
            try {
                importUsageRows(source, id, startedAt, counters)
            } catch (e: Exception) {
                counters.noteError("session $id usage: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        val parentId = row.text("parent_session_id")?.trim()
        if (!parentId.isNullOrBlank()) {
            parentCandidates.add(id to parentId)
        }
        counters.sessionsImported++
    }

    /**
     * Session ka system prompt hash tay karo:
     * 1. hash column hai aur prompt known hai → wahi hash.
     * 2. inline `system_prompt` text hai → hash bana kar prompt
     *    insert karo (asal `_hash_system_prompt` wala tareeka).
     * 3. hash hai par prompt kahin nahi → hash gira do (FK
     *    bachaane ke liye), ginati me darj.
     */
    private suspend fun resolvePromptHash(
        row: Row,
        startedAt: Double,
        knownPromptHashes: MutableSet<String>,
        counters: Counters
    ): String? {
        val hashColumn = row.text("system_prompt_hash")?.trim()
        if (!hashColumn.isNullOrBlank() && knownPromptHashes.contains(hashColumn)) {
            return hashColumn
        }
        val inlinePrompt = row.text("system_prompt")
        if (!inlinePrompt.isNullOrBlank()) {
            val hash = SessionDB.hashSystemPrompt(inlinePrompt)
            if (!knownPromptHashes.contains(hash)) {
                dao.insertSystemPrompt(
                    SystemPromptEntity(hash = hash, prompt = inlinePrompt, createdAt = startedAt)
                )
                knownPromptHashes.add(hash)
                counters.promptsImported++
            }
            return hash
        }
        if (!hashColumn.isNullOrBlank()) {
            counters.promptRefsDropped++
        }
        return null
    }

    private suspend fun importUsageRows(
        source: SQLiteDatabase,
        sessionId: String,
        startedAt: Double,
        counters: Counters
    ) {
        source.rawQuery(
            "SELECT * FROM session_model_usage WHERE session_id = ?",
            arrayOf(sessionId)
        ).use { cursor ->
            val row = Row(cursor)
            while (cursor.moveToNext()) {
                dao.recordModelUsage(
                    sessionId = sessionId,
                    model = row.text("model") ?: "",
                    billingProvider = row.text("billing_provider") ?: "",
                    billingBaseUrl = row.text("billing_base_url") ?: "",
                    billingMode = row.text("billing_mode") ?: "",
                    task = row.text("task") ?: "",
                    apiCallCount = (row.long("api_call_count") ?: 0L).toIntClamped(),
                    inputTokens = row.long("input_tokens") ?: 0L,
                    outputTokens = row.long("output_tokens") ?: 0L,
                    cacheReadTokens = row.long("cache_read_tokens") ?: 0L,
                    cacheWriteTokens = row.long("cache_write_tokens") ?: 0L,
                    reasoningTokens = row.long("reasoning_tokens") ?: 0L,
                    estimatedCostUsd = row.real("estimated_cost_usd") ?: 0.0,
                    actualCostUsd = row.real("actual_cost_usd") ?: 0.0,
                    costStatus = row.text("cost_status"),
                    costSource = row.text("cost_source"),
                    now = row.real("last_seen") ?: row.real("first_seen") ?: startedAt
                )
                counters.usageRowsImported++
            }
        }
    }

    // -- Rows padhna ---------------------------------------------------

    private fun readMessage(row: Row, sessionId: String, counters: Counters): MessageEntity? {
        val role = row.text("role")?.trim()
        if (role.isNullOrBlank()) {
            counters.messagesSkipped++
            counters.noteError("session $sessionId: ek message ka role khaali tha — chhod diya")
            return null
        }
        val activeRaw = row.long("active")
        val active = if (activeRaw != null && activeRaw == 0L) 0 else 1
        return MessageEntity(
            sessionId = sessionId,
            role = role,
            content = row.text("content"),
            toolCallId = row.text("tool_call_id"),
            toolCalls = row.text("tool_calls"),
            toolName = row.text("tool_name"),
            timestamp = row.real("timestamp") ?: 0.0,
            tokenCount = (row.long("token_count") ?: 0L).toIntClamped(),
            // Asal read path: `reasoning` pehle, na ho toh
            // `reasoning_content` (hermes_state_messages ki tarah).
            reasoning = row.text("reasoning") ?: row.text("reasoning_content"),
            metadataJson = messageMetadataJson(row),
            active = active
        )
    }

    /** Ek cursor row ko naam se padhne wala saathi (ghayab column = null). */
    private class Row(private val cursor: Cursor) {
        private val indices = HashMap<String, Int>()

        private fun index(column: String): Int {
            val cached = indices[column]
            if (cached != null) return cached
            val found = cursor.getColumnIndex(column)
            indices[column] = found
            return found
        }

        fun text(column: String): String? {
            val i = index(column)
            if (i < 0 || cursor.isNull(i)) return null
            return when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_STRING -> cursor.getString(i)
                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i).toString()
                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).toString()
                else -> null
            }
        }

        fun real(column: String): Double? {
            val i = index(column)
            if (i < 0 || cursor.isNull(i)) return null
            return when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i).toDouble()
                Cursor.FIELD_TYPE_STRING -> cursor.getString(i)?.toDoubleOrNull()
                else -> null
            }
        }

        fun long(column: String): Long? {
            val i = index(column)
            if (i < 0 || cursor.isNull(i)) return null
            return when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).toLong()
                Cursor.FIELD_TYPE_STRING -> cursor.getString(i)?.toLongOrNull()
                    ?: cursor.getString(i)?.toDoubleOrNull()?.toLong()
                else -> null
            }
        }
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean {
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf(name)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    // -- Metadata ------------------------------------------------------

    /** Production ke extra session fields metadataJson me sambhalo. */
    private fun sessionMetadataJson(row: Row): String {
        val builder = buildJsonObject {
            baseMetadataObject(row.text("metadata_json"))?.let { base ->
                for ((key, value) in base) put(key, value)
            }
            put("migrated_from", "python_state_db")
            putText(row, "model")
            putText(row, "title_source")
            putText(row, "profile_name")
            putText(row, "transport_profile")
            putText(row, "created_source")
            putText(row, "cwd")
            putText(row, "git_branch")
            putText(row, "git_repo_root")
            putText(row, "billing_provider")
            putText(row, "billing_base_url")
            putText(row, "billing_mode")
            putText(row, "cost_status")
            putText(row, "cost_source")
            putText(row, "session_key")
            putText(row, "chat_id")
            putText(row, "chat_type")
            putText(row, "thread_id")
            putText(row, "display_name")
            putText(row, "user_id")
            putText(row, "handoff_platform")
            putText(row, "last_activity_description")
            putJsonText(row, "model_config")
            putJsonText(row, "origin_json")
            row.real("estimated_cost_usd")?.let { put("estimated_cost_usd", it) }
            row.real("actual_cost_usd")?.let { put("actual_cost_usd", it) }
            row.real("last_activity_at")?.let { put("last_activity_at", it) }
            row.long("api_call_count")?.takeIf { it > 0 }?.let { put("api_call_count", it) }
            putFlag(row, "archived")
            putFlag(row, "auto_archived")
            putFlag(row, "pinned")
            putFlag(row, "hidden")
        }
        return json.encodeToString(JsonObject.serializer(), builder)
    }

    /** Production ke extra message fields metadataJson me sambhalo. */
    private fun messageMetadataJson(row: Row): String {
        val base = baseMetadataObject(row.text("metadata_json"))
        val hasExtras = listOf(
            "finish_reason", "platform_message_id", "message_uid",
            "effect_disposition", "display_kind", "display_metadata",
            "reasoning_details", "codex_reasoning_items", "codex_message_items"
        ).any { row.text(it) != null } ||
            (row.long("observed") ?: 0L) != 0L ||
            (row.long("compacted") ?: 0L) != 0L ||
            (row.long("_compressed_summary") ?: 0L) != 0L
        val nothingToStore = base == null && !hasExtras
        if (nothingToStore) return "{}"
        val builder = buildJsonObject {
            base?.let { for ((key, value) in it) put(key, value) }
            putText(row, "finish_reason")
            putText(row, "platform_message_id")
            putText(row, "message_uid")
            putText(row, "effect_disposition")
            putText(row, "display_kind")
            putJsonText(row, "display_metadata")
            putJsonText(row, "reasoning_details")
            putJsonText(row, "codex_reasoning_items")
            putJsonText(row, "codex_message_items")
            putFlag(row, "observed")
            putFlag(row, "compacted")
            putFlag(row, "_compressed_summary")
        }
        return json.encodeToString(JsonObject.serializer(), builder)
    }

    private fun baseMetadataObject(raw: String?): JsonObject? {
        if (raw.isNullOrBlank()) return null
        return try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (e: Exception) {
            null
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putText(row: Row, column: String) {
        val value = row.text(column)
        if (!value.isNullOrBlank()) put(column, value)
    }

    /** JSON text column — parse ho toh element, warna kachcha string. */
    private fun kotlinx.serialization.json.JsonObjectBuilder.putJsonText(row: Row, column: String) {
        val value = row.text(column)
        if (value.isNullOrBlank()) return
        val parsed = try {
            json.parseToJsonElement(value)
        } catch (e: Exception) {
            null
        }
        if (parsed != null && parsed !is JsonNull) {
            put(column, parsed)
        } else if (parsed == null) {
            put(column, value)
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putFlag(row: Row, column: String) {
        val value = row.long(column)
        if (value != null && value != 0L) put(column, true)
    }

    // -- Parent jodna (SessionPortability wala niyam) -------------------

    private suspend fun attachParents(candidates: List<Pair<String, String>>): Int {
        var detached = 0
        for ((childId, parentId) in candidates) {
            val badParent = parentId == childId ||
                dao.getSession(parentId) == null ||
                wouldCreateCycle(childId, parentId)
            if (badParent) {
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

    // -- Hisab ----------------------------------------------------------

    /** Asal `_tool_calls_len`: list ho toh uski lambai, aur sach-much ka koi aur roop ho toh 1, warna 0. */
    private fun countToolCalls(toolCallsJson: String?): Int {
        if (toolCallsJson.isNullOrBlank()) return 0
        val parsed = try {
            json.parseToJsonElement(toolCallsJson)
        } catch (e: Exception) {
            return 0
        }
        return when (parsed) {
            is JsonArray -> parsed.size
            is JsonNull -> 0
            else -> 1
        }
    }

    private fun Long.toIntClamped(): Int = when {
        this > Int.MAX_VALUE -> Int.MAX_VALUE
        this < Int.MIN_VALUE -> Int.MIN_VALUE
        else -> toInt()
    }
}
