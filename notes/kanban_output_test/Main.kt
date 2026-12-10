package kanbanOutputTest

import com.hermes.agent.plugins.kanban.KanbanGraph
import com.hermes.agent.plugins.kanban.KanbanOutput
import com.hermes.agent.plugins.kanban.KanbanTasks

/** Kanban output oracle — Kotlin side. TZ=Asia/Kolkata (run_test.sh se). */
fun sortDeep(value: Any?): Any? = when (value) {
    is Map<*, *> -> value.entries.sortedBy { (k, _) -> k.toString() }
        .associate { (k, v) -> k.toString() to sortDeep(v) }
    is List<*> -> value.map { sortDeep(it) }
    else -> value
}

fun emit(tag: String, obj: Any?) {
    // Indented JSON me asli newlines hote hain — CASE line ek hi line
    // rehni chahiye, isliye unhe literal \n bana do (Python side bhi).
    println("CASE|$tag|${KanbanGraph.pythonJson(sortDeep(obj)).replace("\n", "\\n")}")
}

fun main() {
    // fmtTs
    emit("fmt_ts", mapOf(
        "null" to KanbanOutput.fmtTs(null),
        "zero" to KanbanOutput.fmtTs(0L),
        "t" to KanbanOutput.fmtTs(1780000000L),
        "neg" to KanbanOutput.fmtTs(-1L),
        "epoch_day" to KanbanOutput.fmtTs(86400L)
    ))

    // dumpsIndented ascii false/true
    val nested: Map<String, Any?> = mapOf(
        "a" to listOf(1, "x\ny\t\"\\", true, null, 2.5, -3),
        "b" to "héllo→😀",
        "c" to mapOf("d" to emptyMap<String, Any?>(), "e" to emptyList<Any?>())
    )
    emit("dumps_ascii_false", mapOf("v" to KanbanOutput.dumpsIndented(nested, ascii = false)))
    emit("dumps_ascii_true", mapOf("v" to KanbanOutput.dumpsIndented(nested, ascii = true)))
    emit("dumps_empty", mapOf(
        "obj" to KanbanOutput.dumpsIndented(emptyMap<String, Any?>()),
        "arr" to KanbanOutput.dumpsIndented(emptyList<Any?>()),
        "str" to KanbanOutput.dumpsIndented("plain")
    ))

    // quoteAscii
    emit("quote_ascii", mapOf(
        "plain" to KanbanOutput.quoteAscii("abc"),
        "unicode" to KanbanOutput.quoteAscii("héllo→😀"),
        "controls" to KanbanOutput.quoteAscii("a\nb\tc\"d\\e\u0001f")
    ))

    // jsonOut
    val outFalse = KanbanOutput.jsonOut(false, nested)
    val outTrue = KanbanOutput.jsonOut(true, nested)
    val outAscii = KanbanOutput.jsonOut(true, mapOf("u" to "é"), ascii = true)
    emit("json_out", mapOf(
        "false_printed" to outFalse.printed, "false_text" to outFalse.text,
        "true_printed" to outTrue.printed, "true_text" to outTrue.text,
        "ascii_printed" to outAscii.printed, "ascii_text" to outAscii.text
    ))

    // err
    val e1 = KanbanOutput.err("boom")
    val e2 = KanbanOutput.err("nope", 2)
    emit("err", mapOf(
        "rc1" to e1.rc, "line1" to e1.line,
        "rc2" to e2.rc, "line2" to e2.line
    ))

    // bulkApply
    val b1 = KanbanOutput.bulkApply(
        listOf("a", "b", "c"), { it != "b" },
        { "ok $it" }, { "fail $it" }
    )
    val b2 = KanbanOutput.bulkApply(
        emptyList(), { true }, { "ok $it" }, { "fail $it" }
    )
    val b3 = KanbanOutput.bulkApply(
        listOf("x"), { false }, { "ok $it" }, { "fail $it" }
    )
    emit("bulk", mapOf(
        "rc1" to b1.rc, "out1" to b1.outLines, "err1" to b1.errLines,
        "rc2" to b2.rc, "out2" to b2.outLines, "err2" to b2.errLines,
        "rc3" to b3.rc, "out3" to b3.outLines, "err3" to b3.errLines
    ))

    // objDict — field order + subset
    emit("obj_dict", KanbanOutput.objDict(
        mapOf("a" to 1, "b" to "x", "c" to null), listOf("c", "a")
    ))

    // runToDict / attachmentToDict (fromRow se bane objects par)
    val runRow: Map<String, Any?> = mapOf(
        "id" to 7L, "task_id" to "t_abc", "profile" to "main",
        "step_key" to "build", "status" to "done",
        "claim_lock" to null, "claim_expires" to null,
        "worker_pid" to 4242L, "max_runtime_seconds" to 600L,
        "last_heartbeat_at" to null, "started_at" to 1780000000L,
        "ended_at" to 1780000600L, "outcome" to "completed",
        "summary" to "all good", "metadata" to "{\"k\": \"v\", \"n\": 2}",
        "error" to null
    )
    val run = KanbanTasks.Run.fromRow(runRow)
    emit("run_dict", mapOf(
        "show" to KanbanOutput.runToDict(run, KanbanOutput.SHOW_RUN_FIELDS),
        "runs" to KanbanOutput.runToDict(run, KanbanOutput.RUNS_RUN_FIELDS)
    ))
    val attRow: Map<String, Any?> = mapOf(
        "id" to 3L, "task_id" to "t_abc", "filename" to "spec.pdf",
        "stored_path" to "/b/t_abc/spec.pdf", "content_type" to "application/pdf",
        "size" to 12345L, "uploaded_by" to "op", "created_at" to 1780000000L
    )
    val att = KanbanTasks.Attachment.fromRow(attRow)
    emit("attachment_dict", KanbanOutput.attachmentToDict(att))

    // run with null metadata + null profile (edge)
    val runRow2: Map<String, Any?> = mapOf(
        "id" to 8L, "task_id" to "t_def", "profile" to null,
        "step_key" to null, "status" to "running",
        "claim_lock" to "h:1", "claim_expires" to 1780001000L,
        "worker_pid" to null, "max_runtime_seconds" to null,
        "last_heartbeat_at" to 1780000100L, "started_at" to 1780000000L,
        "ended_at" to null, "outcome" to null,
        "summary" to null, "metadata" to "not-json",
        "error" to null
    )
    val run2 = KanbanTasks.Run.fromRow(runRow2)
    emit("run_dict_nulls", mapOf(
        "show" to KanbanOutput.runToDict(run2, KanbanOutput.SHOW_RUN_FIELDS)
    ))

    println("kt_done")
}
