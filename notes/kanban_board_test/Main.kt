package kanbanBoardTest

import com.hermes.agent.plugins.kanban.KanbanBoards
import com.hermes.agent.plugins.kanban.KanbanDb
import com.hermes.agent.plugins.kanban.KanbanJson
import com.hermes.agent.plugins.kanban.KanbanTasks
import com.hermes.agent.plugins.kanban.KanbanWorkflow
import java.io.File
import java.security.MessageDigest

/**
 * Kanban board system oracle — Kotlin side.
 *
 * Usage: MainKt <rootSelf> <rootOther> <fs|interop>
 * - fs: pure cases + filesystem cases apne root par.
 * - interop: doosre root ki "t-board" padh kar CASE emit karta hai.
 *
 * Output: `CASE|<tag>|<json>` lines + `kt_<name>|PASS|FAIL` lines.
 * Paths dono roots ke liye "$ROOT" se normalize hote hain, created_at
 * aur archive timestamps "<ts>" se — taaki Python side se mil sake.
 */
fun main(args: Array<String>) {
    val rootSelf = File(args[0])
    val rootOther = File(args[1])
    val phase = args.getOrNull(2) ?: "fs"

    fun norm(s: String): String {
        // Sirf root paths normalize hote hain. created_at / archive-ts
        // value-level sanitize hote hain (metaOut/archiveOut) — regex
        // se "kb-001"/"s-1" jaise fixed values bhi kat jate the.
        return s.replace(rootSelf.path, "\$ROOT").replace(rootOther.path, "\$ROOT")
    }

    /** Board metadata CASE ke liye: created_at (wall-clock) -> "<ts>". */
    fun metaOut(meta: Map<String, Any?>): Map<String, Any?> {
        val m = LinkedHashMap(meta)
        if (m["created_at"] is Number) m["created_at"] = "<ts>"
        return m
    }

    /** remove_board result ke liye: archive new_path ka trailing ts -> "<ts>". */
    fun archiveOut(result: Map<String, Any?>): Map<String, Any?> {
        val m = LinkedHashMap(result)
        val np = m["new_path"] as? String
        if (np != null) m["new_path"] = np.replace(Regex("-\\d+$"), "-<ts>")
        return m
    }

    fun emit(tag: String, value: Any?) {
        println("CASE|$tag|" + norm(KanbanJson.dumpsCompact(KanbanJson.of(value))))
    }

    fun emitRaw(tag: String, json: String) {
        // json pehle se compact hona chahiye (dumpsCompact se bana ho)
        println("CASE|$tag|" + norm(json))
    }

    fun err(e: Exception): Map<String, Any?> = mapOf("error" to (e.message ?: e::class.simpleName))

    fun ktCheck(name: String, ok: Boolean) {
        println("kt_$name|" + if (ok) "PASS" else "FAIL")
    }

    if (phase == "fs") {
        // ---------- pure cases ----------
        // slug normalize
        val slugInputs: List<String?> = listOf(
            "default", "ATM10-Server", "  My_Board  ", "", "   ", "-bad", "_bad",
            "a".repeat(65), "a".repeat(64), "UPPER_case-1", "has space", "has.dot", "a/b", null
        )
        emit("slug_normalize", mapOf("cases" to slugInputs.map { input ->
            mapOf("in" to input, "out" to try {
                KanbanBoards.normalizeBoardSlug(input)
            } catch (e: IllegalArgumentException) {
                err(e)
            })
        }))

        // display name
        val nameInputs = listOf("atm10-server", "my_board", "a", "a--b", "ATM10-SERVER", "x_y-z", "a1-b2_c3")
        emit("display_name", mapOf("cases" to nameInputs.map { input ->
            mapOf("in" to input, "out" to KanbanBoards.defaultBoardDisplayName(input))
        }))

        // canMove — saare pairs
        val statuses = listOf("triage", "todo", "scheduled", "ready", "running", "blocked", "review", "done", "archived")
        val pairs = mutableListOf<Map<String, Any?>>()
        for (src in statuses) for (dst in statuses) {
            pairs.add(mapOf("src" to src, "dst" to dst, "can" to KanbanWorkflow.DEFAULT_WORKFLOW.canMove(src, dst)))
        }
        pairs.add(mapOf("src" to "todo", "dst" to "nope", "can" to try {
            KanbanWorkflow.DEFAULT_WORKFLOW.canMove("todo", "nope")
        } catch (e: IllegalArgumentException) {
            err(e)
        }))
        pairs.add(mapOf("src" to "nope", "dst" to "todo", "can" to try {
            KanbanWorkflow.DEFAULT_WORKFLOW.canMove("nope", "todo")
        } catch (e: IllegalArgumentException) {
            err(e)
        }))
        emit("can_move", mapOf("pairs" to pairs))

        // workflow dict
        emitRaw("workflow_dict", KanbanJson.dumpsCompact(KanbanJson.of(KanbanWorkflow.DEFAULT_WORKFLOW.toDict())))

        // validate
        val validateCases = mutableListOf<Map<String, Any?>>()
        validateCases.add(mapOf("name" to "default", "result" to try {
            KanbanWorkflow.DEFAULT_WORKFLOW.validate(); "ok"
        } catch (e: IllegalArgumentException) {
            err(e)
        }))
        validateCases.add(mapOf("name" to "dup", "result" to try {
            KanbanWorkflow.Workflow(
                listOf(
                    KanbanWorkflow.Column("a", "A"),
                    KanbanWorkflow.Column("a", "A2")
                ),
                mapOf()
            ).validate(); "ok"
        } catch (e: IllegalArgumentException) {
            err(e)
        }))
        validateCases.add(mapOf("name" to "archived_col", "result" to try {
            KanbanWorkflow.Workflow(
                listOf(KanbanWorkflow.Column("archived", "Archived")),
                mapOf()
            ).validate(); "ok"
        } catch (e: IllegalArgumentException) {
            err(e)
        }))
        validateCases.add(mapOf("name" to "bad_src", "result" to try {
            KanbanWorkflow.Workflow(
                listOf(KanbanWorkflow.Column("todo", "Todo")),
                mapOf("nope" to setOf("todo"))
            ).validate(); "ok"
        } catch (e: IllegalArgumentException) {
            err(e)
        }))
        validateCases.add(mapOf("name" to "bad_dst", "result" to try {
            KanbanWorkflow.Workflow(
                listOf(KanbanWorkflow.Column("todo", "Todo")),
                mapOf("todo" to setOf("nope"))
            ).validate(); "ok"
        } catch (e: IllegalArgumentException) {
            err(e)
        }))
        emit("validate", mapOf("cases" to validateCases))

        // relative age (now fixed)
        val now = 1700000000L
        val ageCases = listOf(
            null to now, (now - 30) to now, (now - 59) to now, (now - 60) to now,
            (now - 3599) to now, (now - 3600) to now, (now - 86399) to now,
            (now - 86400) to now, (now - 172800) to now, (now + 100) to now
        )
        emit("relative_age", mapOf("cases" to ageCases.map { (ts, n) ->
            mapOf("ts" to ts, "now" to n, "out" to KanbanTasks.relativeAge(ts, n))
        }))

        // fmt counts
        emit("fmt_counts", mapOf("cases" to listOf(
            mapOf("in" to mapOf("todo" to 2, "done" to 1), "out" to KanbanTasks.fmtCounts(mapOf("todo" to 2, "done" to 1))),
            mapOf("in" to emptyMap<String, Int>(), "out" to KanbanTasks.fmtCounts(emptyMap())),
            mapOf("in" to emptyMap<String, Int>(), "out" to KanbanTasks.fmtCounts(emptyMap(), "(empty)"))
        )))

        // fixed task row
        val fixedRow: Map<String, Any?> = mapOf(
            "id" to "kb-001", "title" to "Fix the thing", "body" to "Do it well",
            "assignee" to "alice", "status" to "running", "priority" to 2L,
            "created_by" to "radhe", "created_at" to 1700000000L,
            "started_at" to 1700000100L, "completed_at" to null,
            "workspace_kind" to "scratch", "workspace_path" to null,
            "claim_lock" to null, "claim_expires" to null, "tenant" to "acme",
            "branch_name" to "kb-001-fix", "project_id" to null,
            "result" to null, "idempotency_key" to "k1",
            "consecutive_failures" to 0L, "worker_pid" to 1234L,
            "last_failure_error" to null, "max_runtime_seconds" to 3600L,
            "last_heartbeat_at" to 1700000200L, "current_run_id" to 7L,
            "workflow_template_id" to null, "current_step_key" to null,
            "skills" to "[\"kotlin\", \"android\"]",
            "model_override" to "", "provider_override" to null,
            "reasoning_effort" to "high", "max_retries" to null,
            "goal_mode" to 1L, "goal_max_turns" to 5L,
            "session_id" to "s-1", "block_kind" to null,
            "block_recurrences" to 0L, "completion_contract" to "done when green"
        )
        val fixedTask = KanbanTasks.Task.fromRow(fixedRow)
        emit("fmt_task_line", mapOf(
            "line1" to KanbanTasks.fmtTaskLine(fixedTask),
            "line2" to KanbanTasks.fmtTaskLine(fixedTask.copy(status = "triage", assignee = null, tenant = null)),
            "line3" to KanbanTasks.fmtTaskLine(fixedTask.copy(status = "weird"))
        ))
        emitRaw("task_dict", KanbanJson.dumpsCompact(KanbanJson.of(KanbanTasks.taskToDict(fixedTask))))

        // task from_row — full
        emitRaw("task_from_row_full", KanbanJson.dumpsCompact(KanbanJson.of(taskToJsonMap(fixedTask))))

        // legacy fallbacks
        val legacyRow = fixedRow.toMutableMap()
        legacyRow.remove("consecutive_failures")
        legacyRow.remove("last_failure_error")
        legacyRow["spawn_failures"] = 4L
        legacyRow["last_spawn_error"] = "boom"
        val legacyTask = KanbanTasks.Task.fromRow(legacyRow)
        emit("task_from_row_legacy", mapOf(
            "consecutive_failures" to legacyTask.consecutiveFailures,
            "last_failure_error" to legacyTask.lastFailureError
        ))

        // skills variants
        val skillVariants = listOf(
            "[\"x\", \"\", 0, null, 5, true]",
            "{\"a\": 1}",
            "not json",
            null,
            "[]",
            "[\"only\"]"
        )
        emit("task_from_row_skills", mapOf("cases" to skillVariants.map { s ->
            val row = fixedRow.toMutableMap()
            if (s == null) row.remove("skills") else row["skills"] = s
            // missing column case: row me skills hi nahi
            mapOf("in" to s, "out" to try {
                KanbanTasks.Task.fromRow(row).skills
            } catch (e: Exception) {
                err(e)
            })
        }))

        // missing required column
        val missingRow = fixedRow.toMutableMap().also { it.remove("title") }
        emit("task_from_row_missing", try {
            KanbanTasks.Task.fromRow(missingRow); mapOf("result" to "no-error")
        } catch (e: Exception) {
            mapOf("error" to "ERROR")
        })

        // bytes body (lossy): b"hi\xff" — 0xFF akela invalid UTF-8 hai
        val bytesRow = fixedRow.toMutableMap()
        bytesRow["body"] = byteArrayOf('h'.code.toByte(), 'i'.code.toByte(), 0xFF.toByte())
        emit("task_from_row_bytes", mapOf("body" to KanbanTasks.Task.fromRow(bytesRow).body))

        // goal_mode / empty-is-null variants
        val goalCases = listOf(
            mapOf("goal_mode" to 0L, "goal_max_turns" to 0L, "model_override" to ""),
            mapOf("goal_mode" to 1L, "goal_max_turns" to 3L, "model_override" to "gpt-x"),
            mapOf("goal_mode" to "yes", "goal_max_turns" to null, "model_override" to null),
            mapOf("goal_mode" to "", "goal_max_turns" to null, "model_override" to null)
        )
        emit("task_from_row_goal", mapOf("cases" to goalCases.map { g ->
            val row = fixedRow.toMutableMap()
            row["goal_mode"] = g["goal_mode"]
            row["goal_max_turns"] = g["goal_max_turns"]
            row["model_override"] = g["model_override"]
            val t = KanbanTasks.Task.fromRow(row)
            mapOf(
                "goal_mode" to t.goalMode,
                "goal_max_turns" to t.goalMaxTurns,
                "model_override" to t.modelOverride
            )
        }))

        // run / comment / attachment / event
        val runRow: Map<String, Any?> = mapOf(
            "id" to 11L, "task_id" to "kb-001", "profile" to "main",
            "step_key" to null, "status" to "running", "claim_lock" to "lock-1",
            "claim_expires" to 1700001000L, "worker_pid" to 99L,
            "max_runtime_seconds" to 600L, "last_heartbeat_at" to 1700000500L,
            "started_at" to 1700000100L, "ended_at" to null, "outcome" to null,
            "summary" to "working", "metadata" to "{\"step\": 2}",
            "error" to null
        )
        val commentRow: Map<String, Any?> = mapOf(
            "id" to 3L, "task_id" to "kb-001", "author" to "radhe",
            "body" to "looks good", "created_at" to 1700000300L
        )
        val attachRow: Map<String, Any?> = mapOf(
            "id" to 5L, "task_id" to "kb-001", "filename" to "spec.pdf",
            "stored_path" to "/tmp/spec.pdf", "content_type" to "application/pdf",
            "size" to null, "uploaded_by" to "radhe", "created_at" to 1700000400L
        )
        val eventRow: Map<String, Any?> = mapOf(
            "id" to 9L, "task_id" to "kb-001", "kind" to "claimed",
            "payload" to "{\"by\": \"worker\"}", "created_at" to 1700000200L,
            "run_id" to 11L
        )
        emit("run_comment_attachment_event", mapOf(
            "run" to runToJsonMap(KanbanTasks.Run.fromRow(runRow)),
            "comment" to commentToJsonMap(KanbanTasks.Comment.fromRow(commentRow)),
            "attachment" to attachToJsonMap(KanbanTasks.Attachment.fromRow(attachRow)),
            "event" to eventToJsonMap(KanbanTasks.Event.fromRow(eventRow))
        ))
        val runMissing = runRow.toMutableMap().also { it.remove("metadata") }
        emit("run_missing_meta", try {
            KanbanTasks.Run.fromRow(runMissing); mapOf("result" to "no-error")
        } catch (e: Exception) {
            mapOf("error" to "ERROR")
        })

        // JSON round-trip
        val rtObj = mapOf(
            "a" to 1L, "b" to "x\ny", "c" to listOf(1L, 2.5, true, null),
            "d" to mapOf("e" to "ü")
        )
        emit("json_roundtrip", mapOf(
            "dumps" to KanbanJson.dumps(KanbanJson.of(rtObj)),
            "parse_e9" to when (val v = KanbanJson.parse("{\"a\": \"\\u00e9\\ud83d\\ude00\"}")) {
                is KanbanJson.Value.Obj -> (v.entries["a"] as? KanbanJson.Value.Str)?.s
                else -> null
            },
            "parse_bad" to try {
                KanbanJson.parse("{\"a\":}"); "no-error"
            } catch (e: Exception) {
                "ERROR"
            },
            "dumps_5_0" to KanbanJson.dumps(KanbanJson.of(5.0)),
            "dumps_5" to KanbanJson.dumps(KanbanJson.of(5L))
        ))

        // schema
        val sha = MessageDigest.getInstance("SHA-256")
            .digest(KanbanDb.SCHEMA_SQL.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        emit("schema", mapOf("sha256" to sha, "tables" to KanbanDb.TABLES))
        ktCheck("schema_has_tasks", KanbanDb.SCHEMA_SQL.contains("CREATE TABLE IF NOT EXISTS tasks ("))
        ktCheck("schema_has_notify", KanbanDb.SCHEMA_SQL.contains("kanban_notify_subs"))

        // ---------- filesystem cases (apna root) ----------
        val boards = KanbanBoards(home = rootSelf)
        emit("paths", mapOf(
            "db_default" to boards.kanbanDbPath().path,
            "db_board" to boards.kanbanDbPath("atm10-server").path,
            "workspaces" to boards.workspacesRoot().path,
            "attachments" to boards.attachmentsRoot("x").path,
            "logs" to boards.workerLogsDir().path,
            "task_attach" to boards.taskAttachmentsDir("t1").path
        ))
        emit("board_exists", mapOf(
            "default" to boards.boardExists(),
            "nope" to boards.boardExists("nope")
        ))

        val created = boards.createBoard("t-board", name = "T Board", icon = "📌", description = "test board")
        emit("create_board", metaOut(created))
        emit("read_board", metaOut(boards.readBoardMetadata("t-board")))
        val createdAt1 = boards.readBoardMetadata("t-board")["created_at"]
        val createdAgain = boards.createBoard("t-board")
        val createdAt2 = createdAgain["created_at"]
        emit("create_board_again", mapOf(
            "created_at_stable" to (createdAt1 != null && createdAt1 == createdAt2),
            "meta" to metaOut(createdAgain)
        ))
        val written = boards.writeBoardMetadata("t-board", name = "   ", description = "changed")
        emit("write_meta_empty_name", mapOf(
            "name" to written["name"],
            "description" to written["description"],
            "created_at_stable" to (written["created_at"] == createdAt1)
        ))

        // archived board + list
        boards.createBoard("t-old", name = "Old Board")
        val archivedOld = boards.removeBoard("t-old", archive = true)
        emit("archive_old", mapOf(
            "action" to archivedOld["action"],
            "slug" to archivedOld["slug"]
        ))
        boards.createBoard("t-zed")
        // junk dir + file (list me nahi aane chahiye)
        File(boards.boardsRoot(), "JUNK!").mkdirs()
        File(boards.boardsRoot(), "notadir").writeText("x")
        val allBoards = boards.listBoards(includeArchived = true).map { it["slug"] }
        val activeBoards = boards.listBoards(includeArchived = false).map { it["slug"] }
        emit("list_boards", mapOf("all" to allBoards, "active" to activeBoards))

        emit("current_board", mapOf(
            "before" to boards.getCurrentBoard(),
            "set" to boards.setCurrentBoard("t-zed").name,
            "after_set" to boards.getCurrentBoard(),
            "after_clear" to run {
                boards.clearCurrentBoard()
                boards.getCurrentBoard()
            }
        ))

        boards.createBoard("t-gone", name = "Gone Board")
        val removed = boards.removeBoard("t-gone", archive = true)
        val tombstone = boards.readBoardMetadata("t-gone")
        emit("remove_archive", mapOf(
            "result" to archiveOut(removed),
            "tombstone_archived" to tombstone["archived"],
            "tombstone_name" to tombstone["name"],
            "still_listed_active" to boards.listBoards(includeArchived = false).map { it["slug"] }
        ))

        boards.createBoard("t-del")
        val deleted = boards.removeBoard("t-del", archive = false)
        emit("remove_delete", mapOf(
            "result" to deleted,
            "exists_after" to boards.boardExists("t-del")
        ))

        emit("remove_errors", mapOf(
            "default" to try {
                boards.removeBoard("default"); "no-error"
            } catch (e: Exception) {
                err(e)
            },
            "nope" to try {
                boards.removeBoard("nope"); "no-error"
            } catch (e: Exception) {
                err(e)
            },
            "bad_slug" to try {
                boards.createBoard("-bad"); "no-error"
            } catch (e: Exception) {
                err(e)
            },
            "bad_current" to try {
                boards.setCurrentBoard("-bad"); "no-error"
            } catch (e: Exception) {
                err(e)
            }
        ))

        // fenced (marker env = "1")
        val fencedBoards = KanbanBoards(
            home = rootSelf,
            env = System.getenv() + mapOf("HERMES_DELEGATED_CHILD_CONTEXT" to "1")
        )
        emit("fenced", try {
            fencedBoards.writeBoardMetadata("t-board", name = "Nope")
            mapOf("result" to "no-error")
        } catch (e: Exception) {
            err(e)
        })
    } else {
        // ---------- interop: args[0] wale root ki t-board padho ----------
        val boards = KanbanBoards(home = rootSelf)
        emit("read_board_interop", metaOut(boards.readBoardMetadata("t-board")))
        emit("paths_interop", mapOf(
            "db_board" to boards.kanbanDbPath("t-board").path
        ))
    }
}

private fun taskToJsonMap(t: KanbanTasks.Task): Map<String, Any?> = mapOf(
    "id" to t.id, "title" to t.title, "body" to t.body, "assignee" to t.assignee,
    "status" to t.status, "priority" to t.priority, "created_by" to t.createdBy,
    "created_at" to t.createdAt, "started_at" to t.startedAt, "completed_at" to t.completedAt,
    "workspace_kind" to t.workspaceKind, "workspace_path" to t.workspacePath,
    "claim_lock" to t.claimLock, "claim_expires" to t.claimExpires, "tenant" to t.tenant,
    "branch_name" to t.branchName, "project_id" to t.projectId, "result" to t.result,
    "idempotency_key" to t.idempotencyKey, "consecutive_failures" to t.consecutiveFailures,
    "worker_pid" to t.workerPid, "last_failure_error" to t.lastFailureError,
    "max_runtime_seconds" to t.maxRuntimeSeconds, "last_heartbeat_at" to t.lastHeartbeatAt,
    "current_run_id" to t.currentRunId, "workflow_template_id" to t.workflowTemplateId,
    "current_step_key" to t.currentStepKey, "skills" to t.skills,
    "model_override" to t.modelOverride, "provider_override" to t.providerOverride,
    "reasoning_effort" to t.reasoningEffort, "max_retries" to t.maxRetries,
    "goal_mode" to t.goalMode, "goal_max_turns" to t.goalMaxTurns,
    "session_id" to t.sessionId, "block_kind" to t.blockKind,
    "block_recurrences" to t.blockRecurrences, "completion_contract" to t.completionContract
)

private fun runToJsonMap(r: KanbanTasks.Run): Map<String, Any?> = mapOf(
    "id" to r.id, "task_id" to r.taskId, "profile" to r.profile, "step_key" to r.stepKey,
    "status" to r.status, "claim_lock" to r.claimLock, "claim_expires" to r.claimExpires,
    "worker_pid" to r.workerPid, "max_runtime_seconds" to r.maxRuntimeSeconds,
    "last_heartbeat_at" to r.lastHeartbeatAt, "started_at" to r.startedAt,
    "ended_at" to r.endedAt, "outcome" to r.outcome, "summary" to r.summary,
    "metadata" to r.metadata, "error" to r.error
)

private fun commentToJsonMap(c: KanbanTasks.Comment): Map<String, Any?> = mapOf(
    "id" to c.id, "task_id" to c.taskId, "author" to c.author, "body" to c.body,
    "created_at" to c.createdAt
)

private fun attachToJsonMap(a: KanbanTasks.Attachment): Map<String, Any?> = mapOf(
    "id" to a.id, "task_id" to a.taskId, "filename" to a.filename,
    "stored_path" to a.storedPath, "content_type" to a.contentType, "size" to a.size,
    "uploaded_by" to a.uploadedBy, "created_at" to a.createdAt
)

private fun eventToJsonMap(e: KanbanTasks.Event): Map<String, Any?> = mapOf(
    "id" to e.id, "task_id" to e.taskId, "kind" to e.kind,
    "payload" to e.payload, "created_at" to e.createdAt,
    "run_id" to e.runId
)
