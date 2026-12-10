package com.hermes.agent.plugins.kanban

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import java.io.File

/**
 * Kanban board DB ka asal Android roop — [KanbanOps.KanbanOpsDb]
 * aur [KanbanGraph.KanbanGraphDb] dono ek hi SQLite file par
 * (asal `kanban_db.py` ki sqlite3 connection jaisa).
 *
 * - Schema [KanbanDb.SCHEMA_SQL] se banta hai (verbatim DDL);
 *   upar se `completion_contract` optional column ka migration
 *   (asal `_ensure_completion_contract_column` jaisa — column
 *   pehle se ho toh kuch nahi).
 * - Har board ki apni file ([KanbanBoards.kanbanDbPath]);
 *   HermesApp board slug ke hisaab se instance cache karta hai.
 * - Row maan Cursor ke type se bante hain (INTEGER -> Long,
 *   REAL -> Double, TEXT -> String, BLOB -> ByteArray) — kernel
 *   ke opt/req helpers isi aakaar ki ummeed rakhte hain.
 * - Query args hamesha String roop me bandhte hain; SQLite ki
 *   column affinity INTEGER/REAL columns par numeric milaan
 *   khud sambhalti hai. Likhaai (INSERT/UPDATE/DELETE)
 *   SQLiteStatement se type-sahit bandhti hai.
 * - writeTxn: pehle se transaction chal raha ho toh usi me
 *   jud jata hai (SessionDB ke seam jaisa); warna naya
 *   transaction khulta hai.
 */
class KanbanAndroidDb private constructor(
    private val db: SQLiteDatabase
) : KanbanOps.KanbanOpsDb {

    private val graphDb: KanbanGraph.KanbanGraphDb = KanbanAndroidGraphDb(db)

    // -----------------------------------------------------------------
    // Chhote helpers
    // -----------------------------------------------------------------

    private fun rowToMap(cursor: Cursor): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (i in 0 until cursor.columnCount) {
            val name = cursor.getColumnName(i)
            out[name] = when {
                cursor.isNull(i) -> null
                cursor.getType(i) == Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                cursor.getType(i) == Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                cursor.getType(i) == Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                else -> cursor.getString(i)
            }
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    private fun strArgs(args: Array<out Any?>): Array<String> =
        args.map { it?.toString() }.toTypedArray() as Array<String>

    private fun queryRows(sql: String, vararg args: Any?): List<Map<String, Any?>> =
        db.rawQuery(sql, strArgs(args)).use { cursor ->
            val out = mutableListOf<Map<String, Any?>>()
            while (cursor.moveToNext()) out.add(rowToMap(cursor))
            out
        }

    private fun queryOneRow(sql: String, vararg args: Any?): Map<String, Any?>? =
        db.rawQuery(sql, strArgs(args)).use { cursor ->
            if (cursor.moveToFirst()) rowToMap(cursor) else null
        }

    private fun SQLiteStatement.bindValue(index: Int, value: Any?) {
        when (value) {
            null -> bindNull(index)
            is String -> bindString(index, value)
            is Boolean -> bindLong(index, if (value) 1L else 0L)
            is Int -> bindLong(index, value.toLong())
            is Long -> bindLong(index, value)
            is Double -> bindDouble(index, value)
            is Float -> bindDouble(index, value.toDouble())
            is ByteArray -> bindBlob(index, value)
            else -> bindString(index, value.toString())
        }
    }

    /** INSERT chalao; naya rowid wapas (na bane toh -1). */
    private fun insert(sql: String, vararg args: Any?): Long {
        val stmt = db.compileStatement(sql)
        try {
            args.forEachIndexed { i, v -> stmt.bindValue(i + 1, v) }
            return stmt.executeInsert()
        } finally {
            stmt.close()
        }
    }

    /** UPDATE/DELETE chalao; badli hui rows ki ginti wapas. */
    private fun update(sql: String, vararg args: Any?): Int {
        val stmt = db.compileStatement(sql)
        try {
            args.forEachIndexed { i, v -> stmt.bindValue(i + 1, v) }
            return stmt.executeUpdateDelete()
        } finally {
            stmt.close()
        }
    }

    private fun insertMap(table: String, values: Map<String, Any?>): Long {
        val cols = values.keys.toList()
        val sql = "INSERT INTO $table (${cols.joinToString(", ")}) " +
            "VALUES (${cols.joinToString(", ") { "?" }})"
        return insert(sql, *cols.map { values[it] }.toTypedArray())
    }

    private fun updateMapWhere(
        table: String,
        id: Long,
        set: Map<String, Any?>,
        extraWhere: String?
    ): Int {
        if (set.isEmpty()) return 0
        val cols = set.keys.toList()
        val sql = buildString {
            append("UPDATE $table SET ")
            append(cols.joinToString(", ") { "$it = ?" })
            append(" WHERE id = ?")
            if (extraWhere != null) append(extraWhere)
        }
        val args = cols.map { set[it] }.toMutableList<Any?>()
        args.add(id)
        return update(sql, *args.toTypedArray())
    }

    override fun <T> writeTxn(block: () -> T): T {
        if (db.inTransaction()) return block()
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    // -----------------------------------------------------------------
    // KanbanOpsDb — tasks
    // -----------------------------------------------------------------

    override fun taskRow(id: String): Map<String, Any?>? =
        queryOneRow("SELECT * FROM tasks WHERE id = ?", id)

    override fun findTaskIdByIdempotencyKey(key: String): String? =
        queryOneRow(
            "SELECT id FROM tasks WHERE idempotency_key = ? AND status != 'archived' " +
                "ORDER BY created_at ASC LIMIT 1",
            key
        )?.get("id") as? String

    override fun insertTask(values: Map<String, Any?>) {
        insertMap("tasks", values)
    }

    override fun updateTaskWhere(
        id: String,
        set: Map<String, Any?>,
        statusIn: List<String>?,
        currentRunId: Long?,
        blockKindIsNull: Boolean,
        currentRunIdIsNull: Boolean
    ): Int {
        if (set.isEmpty()) return 0
        val cols = set.keys.toList()
        val args = cols.map { set[it] }.toMutableList<Any?>()
        val sql = buildString {
            append("UPDATE tasks SET ")
            append(cols.joinToString(", ") { "$it = ?" })
            append(" WHERE id = ?")
            args.add(id)
            if (statusIn != null) {
                append(" AND status IN (")
                append(statusIn.joinToString(", ") { "?" })
                append(")")
                args.addAll(statusIn)
            }
            if (currentRunId != null) {
                append(" AND current_run_id = ?")
                args.add(currentRunId)
            }
            if (blockKindIsNull) append(" AND block_kind IS NULL")
            if (currentRunIdIsNull) append(" AND current_run_id IS NULL")
        }
        return update(sql, *args.toTypedArray())
    }

    override fun deleteTaskRow(id: String): Int =
        update("DELETE FROM tasks WHERE id = ?", id)

    override fun listTaskRows(
        status: String?,
        assignee: String?,
        tenant: String?,
        limit: Int
    ): List<Map<String, Any?>> {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        if (status != null) {
            where.add("status = ?")
            args.add(status)
        }
        if (assignee != null) {
            where.add("assignee = ?")
            args.add(assignee)
        }
        if (tenant != null) {
            where.add("tenant = ?")
            args.add(tenant)
        }
        val sql = buildString {
            append("SELECT * FROM tasks")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY priority DESC, created_at ASC LIMIT ?")
        }
        args.add(limit)
        return queryRows(sql, *args.toTypedArray())
    }

    override fun allTaskRows(): List<Map<String, Any?>> =
        queryRows("SELECT * FROM tasks ORDER BY priority DESC, created_at ASC")

    override fun parentIds(id: String): List<String> =
        queryRows("SELECT parent_id FROM task_links WHERE child_id = ? ORDER BY parent_id", id)
            .mapNotNull { it["parent_id"] as? String }

    override fun childIds(id: String): List<String> =
        queryRows("SELECT child_id FROM task_links WHERE parent_id = ? ORDER BY child_id", id)
            .mapNotNull { it["child_id"] as? String }

    override fun parentStatuses(id: String): List<String> =
        queryRows(
            "SELECT t.status FROM tasks t JOIN task_links l ON l.parent_id = t.id " +
                "WHERE l.child_id = ?",
            id
        ).mapNotNull { it["status"] as? String }

    override fun insertLink(parentId: String, childId: String): Boolean =
        insert(
            "INSERT OR IGNORE INTO task_links (parent_id, child_id) VALUES (?, ?)",
            parentId, childId
        ) != -1L

    override fun deleteLink(parentId: String, childId: String): Boolean =
        update(
            "DELETE FROM task_links WHERE parent_id = ? AND child_id = ?",
            parentId, childId
        ) > 0

    override fun insertComment(taskId: String, author: String, body: String, createdAt: Long): Long =
        insert(
            "INSERT INTO task_comments (task_id, author, body, created_at) VALUES (?, ?, ?, ?)",
            taskId, author, body, createdAt
        )

    override fun commentRows(taskId: String): List<Map<String, Any?>> =
        queryRows("SELECT * FROM task_comments WHERE task_id = ? ORDER BY id ASC", taskId)

    override fun appendEvent(
        taskId: String,
        runId: Long?,
        kind: String,
        payloadJson: String?,
        createdAt: Long
    ): Long = insert(
        "INSERT INTO task_events (task_id, run_id, kind, payload, created_at) VALUES (?, ?, ?, ?, ?)",
        taskId, runId, kind, payloadJson, createdAt
    )

    override fun eventRows(taskId: String): List<Map<String, Any?>> =
        queryRows("SELECT * FROM task_events WHERE task_id = ? ORDER BY id ASC", taskId)

    override fun latestEventRow(taskId: String, kind: String, runId: Long?): Map<String, Any?>? {
        return if (runId != null) {
            queryOneRow(
                "SELECT * FROM task_events WHERE task_id = ? AND kind = ? AND run_id = ? " +
                    "ORDER BY id DESC LIMIT 1",
                taskId, kind, runId
            )
        } else {
            queryOneRow(
                "SELECT * FROM task_events WHERE task_id = ? AND kind = ? ORDER BY id DESC LIMIT 1",
                taskId, kind
            )
        }
    }

    override fun insertRun(values: Map<String, Any?>): Long = insertMap("task_runs", values)

    override fun runRow(id: Long): Map<String, Any?>? =
        queryOneRow("SELECT * FROM task_runs WHERE id = ?", id)

    override fun runRows(taskId: String): List<Map<String, Any?>> =
        queryRows("SELECT * FROM task_runs WHERE task_id = ? ORDER BY id ASC", taskId)

    override fun updateRunWhere(id: Long, set: Map<String, Any?>, onlyIfOpen: Boolean): Int =
        updateMapWhere("task_runs", id, set, if (onlyIfOpen) " AND ended_at IS NULL" else null)

    override fun insertAttachment(values: Map<String, Any?>): Long =
        insertMap("task_attachments", values)

    override fun attachmentRows(taskId: String): List<Map<String, Any?>> =
        queryRows("SELECT * FROM task_attachments WHERE task_id = ? ORDER BY id ASC", taskId)

    override fun attachmentRow(id: Long): Map<String, Any?>? =
        queryOneRow("SELECT * FROM task_attachments WHERE id = ?", id)

    override fun deleteAttachmentRow(id: Long): Int =
        update("DELETE FROM task_attachments WHERE id = ?", id)

    override fun deleteRelations(taskId: String) {
        update("DELETE FROM task_links WHERE parent_id = ? OR child_id = ?", taskId, taskId)
        update("DELETE FROM kanban_notify_subs WHERE task_id = ?", taskId)
    }

    override fun statusCounts(): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (row in queryRows("SELECT status, COUNT(*) AS n FROM tasks GROUP BY status")) {
            val status = row["status"] as? String ?: continue
            out[status] = (row["n"] as? Number)?.toInt() ?: 0
        }
        return out
    }

    override fun graphDb(): KanbanGraph.KanbanGraphDb = graphDb

    companion object {
        /**
         * Board file kholo (na ho toh banao) aur schema taiyaar
         * karo. Har statement alag chalti hai — SQLiteDatabase
         * ek baar me ek hi statement chalata hai, isliye
         * SCHEMA_SQL ki comment lines pehle hatayi jati hain
         * (comments me semicolon hain; bina hataye split
         * tootega). DDL me koi string literal "--" nahi rakhta,
         * isliye line ke pehle "--" par kaatna surakshit hai.
         */
        fun open(dbFile: File): KanbanAndroidDb {
            dbFile.parentFile?.mkdirs()
            val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            try {
                db.execSQL("PRAGMA foreign_keys = ON")
                val cleaned = KanbanDb.SCHEMA_SQL.lineSequence()
                    .map { line ->
                        val idx = line.indexOf("--")
                        if (idx >= 0) line.substring(0, idx) else line
                    }
                    .joinToString("\n")
                for (statement in cleaned.split(';')) {
                    val sql = statement.trim()
                    if (sql.isNotEmpty()) db.execSQL(sql)
                }
                ensureCompletionContractColumn(db)
            } catch (e: Exception) {
                db.close()
                throw e
            }
            return KanbanAndroidDb(db)
        }

        /** Asal optional-column migration: column na ho toh jodo. */
        private fun ensureCompletionContractColumn(db: SQLiteDatabase) {
            val columns = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(tasks)", null).use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) columns.add(cursor.getString(nameIdx))
            }
            if ("completion_contract" !in columns) {
                db.execSQL("ALTER TABLE tasks ADD COLUMN completion_contract TEXT")
            }
        }
    }
}

/**
 * [KanbanGraph.KanbanGraphDb] ka SQLite roop — wahi DB jo
 * [KanbanAndroidDb] kholta hai (har method ke docstring wali
 * SQL hu-ba-hu).
 */
private class KanbanAndroidGraphDb(
    private val db: SQLiteDatabase
) : KanbanGraph.KanbanGraphDb {

    private fun rowToMap(cursor: Cursor): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (i in 0 until cursor.columnCount) {
            val name = cursor.getColumnName(i)
            out[name] = when {
                cursor.isNull(i) -> null
                cursor.getType(i) == Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                cursor.getType(i) == Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                cursor.getType(i) == Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                else -> cursor.getString(i)
            }
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    private fun strArgs(args: Array<out Any?>): Array<String> =
        args.map { it?.toString() }.toTypedArray() as Array<String>

    private fun queryRows(sql: String, vararg args: Any?): List<Map<String, Any?>> =
        db.rawQuery(sql, strArgs(args)).use { cursor ->
            val out = mutableListOf<Map<String, Any?>>()
            while (cursor.moveToNext()) out.add(rowToMap(cursor))
            out
        }

    private fun queryOneRow(sql: String, vararg args: Any?): Map<String, Any?>? =
        db.rawQuery(sql, strArgs(args)).use { cursor ->
            if (cursor.moveToFirst()) rowToMap(cursor) else null
        }

    private fun SQLiteStatement.bindValue(index: Int, value: Any?) {
        when (value) {
            null -> bindNull(index)
            is String -> bindString(index, value)
            is Boolean -> bindLong(index, if (value) 1L else 0L)
            is Int -> bindLong(index, value.toLong())
            is Long -> bindLong(index, value)
            is Double -> bindDouble(index, value)
            is Float -> bindDouble(index, value.toDouble())
            is ByteArray -> bindBlob(index, value)
            else -> bindString(index, value.toString())
        }
    }

    private fun exec(sql: String, vararg args: Any?) {
        val stmt = db.compileStatement(sql)
        try {
            args.forEachIndexed { i, v -> stmt.bindValue(i + 1, v) }
            stmt.execute()
        } finally {
            stmt.close()
        }
    }

    override fun parentRows(ids: List<String>): List<KanbanGraph.ParentRow> {
        if (ids.isEmpty()) return emptyList()
        val placeholders = ids.joinToString(", ") { "?" }
        return queryRows(
            "SELECT id, status, tenant FROM tasks WHERE id IN ($placeholders)",
            *ids.toTypedArray()
        ).map { row ->
            KanbanGraph.ParentRow(
                id = row["id"] as String,
                status = row["status"] as String,
                tenant = row["tenant"] as? String
            )
        }
    }

    override fun rootForDecompose(id: String): KanbanGraph.RootRow? =
        queryOneRow(
            "SELECT id, status, tenant, workspace_kind, workspace_path FROM tasks WHERE id = ?",
            id
        )?.let { row ->
            KanbanGraph.RootRow(
                id = row["id"] as String,
                status = row["status"] as String,
                tenant = row["tenant"] as? String,
                workspaceKind = row["workspace_kind"] as? String,
                workspacePath = row["workspace_path"] as? String
            )
        }

    override fun hasEvent(taskId: String, kind: String): Boolean =
        queryOneRow(
            "SELECT 1 AS one FROM task_events WHERE task_id = ? AND kind = ? LIMIT 1",
            taskId, kind
        ) != null

    override fun maxEventId(taskId: String): Long =
        (queryOneRow(
            "SELECT COALESCE(MAX(id), 0) AS max_id FROM task_events WHERE task_id = ?",
            taskId
        )?.get("max_id") as? Number)?.toLong() ?: 0L

    override fun insertTask(task: KanbanGraph.NewTask) {
        exec(
            "INSERT INTO tasks (id, title, body, assignee, status, workspace_kind, " +
                "workspace_path, tenant, created_at, created_by) " +
                "VALUES (?, ?, ?, ?, 'todo', ?, ?, ?, ?, ?)",
            task.id, task.title, task.body, task.assignee,
            task.workspaceKind, task.workspacePath, task.tenant,
            task.createdAt, task.createdBy
        )
    }

    override fun link(parentId: String, childId: String) {
        exec(
            "INSERT OR IGNORE INTO task_links (parent_id, child_id) VALUES (?, ?)",
            parentId, childId
        )
    }

    override fun appendEvent(
        taskId: String,
        kind: String,
        payloadJson: String?,
        runId: Long?,
        nowSec: Long
    ) {
        exec(
            "INSERT INTO task_events (task_id, run_id, kind, payload, created_at) " +
                "VALUES (?, ?, ?, ?, ?)",
            taskId, runId, kind, payloadJson, nowSec
        )
    }

    override fun insertComment(taskId: String, author: String, body: String, createdAt: Long) {
        exec(
            "INSERT INTO task_comments (task_id, author, body, created_at) VALUES (?, ?, ?, ?)",
            taskId, author, body, createdAt
        )
    }

    override fun updateSessionIdFromCreator(taskId: String, creatorId: String) {
        exec(
            "UPDATE tasks SET session_id = COALESCE(session_id, " +
                "(SELECT session_id FROM tasks WHERE id = ?)) WHERE id = ?",
            creatorId, taskId
        )
    }

    override fun inheritNotifySubs(childId: String, parents: List<String>, createdAt: Long) {
        val cursorEventId = maxEventId(childId)
        val seen = mutableSetOf<String>()
        for (parent in parents) {
            if (parent.isEmpty() || !seen.add(parent)) continue
            exec(
                "INSERT OR IGNORE INTO kanban_notify_subs " +
                    "(task_id, platform, chat_id, chat_type, delivery_mode, thread_id, " +
                    "user_id, created_at, last_event_id) " +
                    "SELECT ?, platform, chat_id, COALESCE(chat_type, 'dm'), " +
                    "COALESCE(delivery_mode, 'notify'), thread_id, user_id, ?, ? " +
                    "FROM kanban_notify_subs WHERE task_id = ?",
                childId, createdAt, cursorEventId, parent
            )
        }
    }

    override fun updateRootAfterDecompose(taskId: String, assignee: String?) {
        if (assignee != null) {
            exec(
                "UPDATE tasks SET status = 'todo', assignee = ? WHERE id = ?",
                assignee, taskId
            )
        } else {
            exec("UPDATE tasks SET status = 'todo' WHERE id = ?", taskId)
        }
    }

    override fun todoBlockedRows(): List<KanbanGraph.TodoBlockedRow> =
        queryRows(
            "SELECT id, status, consecutive_failures, max_retries FROM tasks " +
                "WHERE status IN ('todo', 'blocked')"
        ).map { row ->
            KanbanGraph.TodoBlockedRow(
                id = row["id"] as String,
                status = row["status"] as String,
                consecutiveFailures = (row["consecutive_failures"] as? Number)?.toLong(),
                maxRetries = (row["max_retries"] as? Number)?.toLong()
            )
        }

    override fun parentStatuses(taskId: String): List<String> =
        queryRows(
            "SELECT t.status FROM tasks t JOIN task_links l ON l.parent_id = t.id " +
                "WHERE l.child_id = ?",
            taskId
        ).mapNotNull { it["status"] as? String }

    override fun latestBlockKind(taskId: String): String? =
        queryOneRow(
            "SELECT kind FROM task_events WHERE task_id = ? AND kind IN ('blocked', 'unblocked') " +
                "ORDER BY id DESC LIMIT 1",
            taskId
        )?.get("kind") as? String

    override fun latestGaveUpPayload(taskId: String): String? =
        queryOneRow(
            "SELECT payload FROM task_events WHERE task_id = ? AND kind = 'gave_up' " +
                "AND id > COALESCE((SELECT MAX(id) FROM task_events WHERE task_id = ? " +
                "AND kind = 'unblocked'), 0) ORDER BY id DESC LIMIT 1",
            taskId, taskId
        )?.get("payload") as? String

    override fun latestLifecyclePayload(taskId: String): String? {
        val kinds = KanbanGraph.RESUME_EVENT_KINDS
        val placeholders = kinds.joinToString(", ") { "?" }
        val args = mutableListOf<Any?>(taskId)
        args.addAll(kinds)
        return queryOneRow(
            "SELECT payload FROM task_events WHERE task_id = ? AND kind IN ($placeholders) " +
                "ORDER BY id DESC LIMIT 1",
            *args.toTypedArray()
        )?.get("payload") as? String
    }

    override fun setStatusIf(taskId: String, newStatus: String, expectedOld: String) {
        exec(
            "UPDATE tasks SET status = ? WHERE id = ? AND status = ?",
            newStatus, taskId, expectedOld
        )
    }

    override fun <T> writeTxn(block: () -> T): T {
        if (db.inTransaction()) return block()
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }
}
