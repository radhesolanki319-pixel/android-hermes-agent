package com.hermes.agent.plugins.kanban

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Kanban CLI output helpers — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_output.py` — text / `--json` output
 * helpers jo `hermes kanban` CLI modules share karte hain.
 *
 * Jo pehle se `KanbanTasks.kt` / `KanbanWorkflow.kt` me hai (core slice):
 * `_STATUS_ICONS` (`KanbanWorkflow.STATUS_ICONS`), `_TASK_DICT_FIELDS` +
 * `_task_to_dict` (`KanbanTasks.TASK_DICT_FIELDS` / `taskToDict`),
 * `_fmt_counts` (`KanbanTasks.fmtCounts`), `_fmt_task_line`
 * (`KanbanTasks.fmtTaskLine`) — yaha dobara nahi likhe gaye.
 *
 * Baaki yaha hai: `_fmt_ts`, `_print_json` / `_json_out`, `_err`,
 * `_bulk_apply`, `_obj_dict`, run/attachment dicts.
 *
 * Print wale helpers (stdout/stderr) library code me print nahi karte —
 * lines + return code lautate hain; caller (CLI/route) print karta hai.
 * Isse oracle dono taraf ke text ko barabar kar sakta hai.
 */
object KanbanOutput {

    /** Asal `_SHOW_RUN_FIELDS` (ek run dikhane par). */
    val SHOW_RUN_FIELDS: List<String> = listOf(
        "id", "profile", "step_key", "status", "outcome", "summary", "error",
        "metadata", "worker_pid", "started_at", "ended_at"
    )

    /** Asal `_RUNS_RUN_FIELDS` (`kanban runs` list par). */
    val RUNS_RUN_FIELDS: List<String> = listOf(
        "id", "profile", "status", "outcome", "started_at", "ended_at",
        "summary", "error", "metadata", "worker_pid", "step_key"
    )

    /** Asal `_ATTACHMENT_FIELDS`. */
    val ATTACHMENT_FIELDS: List<String> = listOf(
        "id", "filename", "content_type", "size", "uploaded_by", "stored_path", "created_at"
    )

    private val TS_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /**
     * Asal `_fmt_ts`: `%Y-%m-%d %H:%M` local time; falsy ts par `""`.
     * Python `time.localtime` jaisa — JVM default zone (TZ env se).
     */
    fun fmtTs(ts: Long?): String {
        if (ts == null || ts == 0L) return ""
        return Instant.ofEpochSecond(ts).atZone(ZoneId.systemDefault()).format(TS_FORMAT)
    }

    /** Python `json.dumps(obj, indent=2, ensure_ascii=...)` (print wala roop). */
    fun dumpsIndented(value: Any?, ascii: Boolean = false): String {
        val v = KanbanJson.of(value)
        return buildString { dumpIndented(v, 0, ascii) }
    }

    private fun StringBuilder.dumpIndented(v: KanbanJson.Value, indent: Int, ascii: Boolean) {
        val q: (String) -> String = if (ascii) ::quoteAscii else KanbanJson::quote
        when (v) {
            is KanbanJson.Value.Str -> append(q(v.s))
            is KanbanJson.Value.Num -> append(v.raw)
            is KanbanJson.Value.Bool -> append(if (v.b) "true" else "false")
            KanbanJson.Value.Null -> append("null")
            is KanbanJson.Value.Arr -> {
                if (v.items.isEmpty()) {
                    append("[]")
                } else {
                    append("[\n")
                    v.items.forEachIndexed { i, item ->
                        append("  ".repeat(indent + 1))
                        dumpIndented(item, indent + 1, ascii)
                        if (i < v.items.size - 1) append(",")
                        append("\n")
                    }
                    append("  ".repeat(indent))
                    append("]")
                }
            }
            is KanbanJson.Value.Obj -> {
                if (v.entries.isEmpty()) {
                    append("{}")
                } else {
                    append("{\n")
                    v.entries.entries.toList().forEachIndexed { i, (k, item) ->
                        append("  ".repeat(indent + 1))
                        append(q(k))
                        append(": ")
                        dumpIndented(item, indent + 1, ascii)
                        if (i < v.entries.size - 1) append(",")
                        append("\n")
                    }
                    append("  ".repeat(indent))
                    append("}")
                }
            }
        }
    }

    /**
     * Python `json.dumps(..., ensure_ascii=True)` escaping: control chars
     * `KanbanJson.quote` jaise, non-ASCII `\uXXXX` (BMP se bahar wale
     * surrogate pair me).
     */
    fun quoteAscii(s: String): String = buildString {
        append('"')
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch == '\b' -> append("\\b")
                ch == '\u000C' -> append("\\f")
                ch.code < 0x20 -> append("\\u%04x".format(ch.code))
                ch.code < 0x7F -> append(ch)
                Character.isHighSurrogate(ch) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    append("\\u%04x".format(ch.code))
                    append("\\u%04x".format(s[i + 1].code))
                    i++
                }
                else -> append("\\u%04x".format(ch.code))
            }
            i++
        }
        append('"')
    }

    /** Asal `_print_json` ka text (print caller karta hai). */
    fun printJsonText(obj: Any?, ascii: Boolean = false): String = dumpsIndented(obj, ascii)

    /** Asal `_json_out`: `--json` ho toh JSON text + true, warna false. */
    data class JsonOutResult(val printed: Boolean, val text: String?)

    fun jsonOut(jsonFlag: Boolean, obj: Any?, ascii: Boolean = false): JsonOutResult {
        if (!jsonFlag) return JsonOutResult(false, null)
        return JsonOutResult(true, printJsonText(obj, ascii))
    }

    /** Asal `_err`: stderr line + rc (default 1). */
    data class ErrResult(val rc: Int, val line: String)

    fun err(msg: String, rc: Int = 1): ErrResult = ErrResult(rc, msg)

    /** Asal `_bulk_apply`: har id par op, ok stdout / fail stderr, koi fail ho toh rc 1. */
    data class BulkResult(val rc: Int, val outLines: List<String>, val errLines: List<String>)

    fun bulkApply(
        ids: Iterable<String>,
        op: (String) -> Boolean,
        okMsg: (String) -> String,
        failMsg: (String) -> String
    ): BulkResult {
        var failed = false
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        for (tid in ids) {
            if (op(tid)) out.add(okMsg(tid)) else {
                failed = true
                err.add(failMsg(tid))
            }
        }
        return BulkResult(if (failed) 1 else 0, out, err)
    }

    /** Asal `_obj_dict`: diye gaye fields ko object se dict banao (field order barkarar). */
    fun objDict(obj: Map<String, Any?>, fields: List<String>): Map<String, Any?> {
        val d = LinkedHashMap<String, Any?>()
        for (f in fields) d[f] = obj[f]
        return d
    }

    /** `KanbanJson.Value` -> sada Kotlin value (dict ke andar metadata ke liye). */
    fun valueToAny(v: KanbanJson.Value?): Any? = when (v) {
        null -> null
        is KanbanJson.Value.Str -> v.s
        is KanbanJson.Value.Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull() ?: v.raw
        is KanbanJson.Value.Bool -> v.b
        KanbanJson.Value.Null -> null
        is KanbanJson.Value.Arr -> v.items.map { valueToAny(it) }
        is KanbanJson.Value.Obj -> v.entries.mapValues { (_, item) -> valueToAny(item) }
    }

    /** Asal `_obj_dict(run, _SHOW_RUN_FIELDS)` / `_RUNS_RUN_FIELDS`. */
    fun runToDict(run: KanbanTasks.Run, fields: List<String>): Map<String, Any?> {
        val values: Map<String, Any?> = mapOf(
            "id" to run.id,
            "profile" to run.profile,
            "step_key" to run.stepKey,
            "status" to run.status,
            "outcome" to run.outcome,
            "summary" to run.summary,
            "error" to run.error,
            "metadata" to valueToAny(run.metadata),
            "worker_pid" to run.workerPid,
            "started_at" to run.startedAt,
            "ended_at" to run.endedAt
        )
        return objDict(values, fields)
    }

    /** Asal `_obj_dict(attachment, _ATTACHMENT_FIELDS)`. */
    fun attachmentToDict(a: KanbanTasks.Attachment, fields: List<String> = ATTACHMENT_FIELDS): Map<String, Any?> {
        val values: Map<String, Any?> = mapOf(
            "id" to a.id,
            "filename" to a.filename,
            "content_type" to a.contentType,
            "size" to a.size,
            "uploaded_by" to a.uploadedBy,
            "stored_path" to a.storedPath,
            "created_at" to a.createdAt
        )
        return objDict(values, fields)
    }
}
