package com.hermes.agent.tools

import com.hermes.agent.plugins.kanban.KanbanOps
import com.hermes.agent.plugins.kanban.KanbanOps.KanbanOpsDb
import com.hermes.agent.plugins.kanban.KanbanTasks
import com.hermes.agent.plugins.kanban.KanbanTasks.Task
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** ToolJson me na maujud chhote arg helpers (kanban tools ke liye). */
fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

/** Nullable boolean arg (ToolJson.bool default-false deta hai; yaha "na diya" alag pehchanna hai). */
fun JsonObject.boolean(key: String): Boolean? =
    this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()

/** JsonElement -> saada Kotlin value (kernel ke Map<String, Any?> params ke liye). */
fun JsonElement.toAny(): Any? = when (this) {
    is JsonNull -> null
    is JsonObject -> entries.associate { (k, v) -> k to v.toAny() }
    is JsonArray -> map { it.toAny() }
    is JsonPrimitive -> when {
        isString -> content
        booleanOrNull != null -> booleanOrNull
        longOrNull != null -> longOrNull
        doubleOrNull != null -> doubleOrNull
        else -> content
    }
    else -> null
}

/** JsonObject arg -> Map<String, Any?> (metadata / contract jaise params ke liye). */
fun JsonObject.toAnyMap(): Map<String, Any?> = entries.associate { (k, v) -> k to v.toAny() }

/**
 * Kanban tools ka saajha aadhaar — PARITY_LIST §12 (board system)
 * + §6 (kanban tools).
 *
 * Asal roop: `tools/kanban_tools.py` ka context hissa — board
 * resolution, worker ka apna task (asal `HERMES_KANBAN_TASK`),
 * worker guard (dispatcher-spawned worker sirf apne task par
 * worker-tools chala sakta hai), aur natijo ka JSON aakaar.
 *
 * Android roop: board/app wiring [contextProvider] deta hai
 * (HermesApp wiring step). Provider na ho ya board na mile toh
 * har tool saaf error deta hai — jhoota data kabhi nahi.
 */
object KanbanToolSupport {

    /** Ek board par tool chalane ke liye chahiye wali cheezein. */
    class Context(
        val db: KanbanOpsDb,
        /** Current profile — comments/creates ka author. */
        val author: String,
        /** Dispatcher-spawned worker ka apna task id (asal HERMES_KANBAN_TASK), warna null. */
        val ownTaskId: String? = null,
        /** Apne task ka current run id (claim fence ke liye), warna null. */
        val ownRunId: Long? = null,
        /** Board ka attachments root (attach blob ke liye), warna null. */
        val attachmentsRoot: File? = null,
        /** URL download seam (attach_url ke liye): (bytes, contentType). */
        val fetchUrl: ((String) -> Pair<ByteArray, String?>)? = null,
        /** Ab ka samay (epoch seconds) — teston ke liye injectable. */
        val nowSec: () -> Long = { System.currentTimeMillis() / 1000 }
    )

    /** Wiring isse set karta hai: board slug (ya null = active board) -> Context?. */
    @Volatile
    var contextProvider: ((String?) -> Context?)? = null

    fun context(board: String?): Context? = try {
        contextProvider?.invoke(board)
    } catch (e: Exception) {
        null
    }

    const val NOT_WIRED: String =
        "kanban board is not available: no board is wired in this app yet"

    /** task_id arg ya worker ka apna task; dono na hon toh null. */
    fun resolveTaskId(args: JsonObject, ctx: Context): String? {
        val explicit = with(ToolJson) { args.string("task_id") }?.trim()?.takeIf { it.isNotEmpty() }
        return explicit ?: ctx.ownTaskId
    }

    /**
     * Asal `_worker_guard` ka saar: dispatcher worker sirf apne
     * task par worker-tools chala sakta hai. Galti ka sandesh ya
     * null (sab theek).
     */
    fun workerGuard(ctx: Context, toolName: String, taskId: String): String? {
        val own = ctx.ownTaskId ?: return null
        if (taskId != own) {
            return "$toolName refused: a dispatcher-spawned worker may only act on its own task ($own), not $taskId"
        }
        return null
    }

    /** Map/List/String/Number/Boolean/null -> JsonElement (natijo ke liye). */
    fun Any?.toJsonElement(): JsonElement = when (this) {
        null -> JsonNull
        is JsonElement -> this
        is String -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Long -> JsonPrimitive(this)
        is Int -> JsonPrimitive(this)
        is Double -> JsonPrimitive(this)
        is Map<*, *> -> buildJsonObject {
            for ((k, v) in this@toJsonElement) put(k.toString(), v.toJsonElement())
        }
        is List<*> -> buildJsonArray { for (v in this@toJsonElement) add(v.toJsonElement()) }
        else -> JsonPrimitive(toString())
    }

    fun taskSummary(task: Task, db: KanbanOpsDb): Map<String, Any?> = linkedMapOf(
        "id" to task.id,
        "title" to task.title,
        "status" to task.status,
        "assignee" to task.assignee,
        "priority" to task.priority,
        "parents" to db.parentIds(task.id),
        "children" to db.childIds(task.id)
    )

    /**
     * Asal `build_worker_context` ka saar roop: wahi string jo
     * dispatcher spawn par worker ko deta hai — task, parent
     * handoffs, pehle ke prayas (runs), comments. (Asal ke byte-cap
     * wale hisse yaha chhote rakhe gaye hain; koi jhooti jankari
     * nahi, sirf kam kata hua.)
     */
    fun buildWorkerContext(db: KanbanOpsDb, taskId: String): String {
        val task = KanbanOps.getTask(db, taskId) ?: return ""
        val sb = StringBuilder()
        sb.append("## Kanban task ").append(task.id).append("\n")
        sb.append("Title: ").append(task.title).append("\n")
        sb.append("Status: ").append(task.status).append("\n")
        if (task.assignee != null) sb.append("Assignee: ").append(task.assignee).append("\n")
        if (!task.body.isNullOrBlank()) {
            sb.append("\n### Task body\n").append(task.body).append("\n")
        }
        val parents = db.parentIds(taskId)
        if (parents.isNotEmpty()) {
            sb.append("\n### Parent handoffs\n")
            for (pid in parents) {
                val p = KanbanOps.getTask(db, pid) ?: continue
                sb.append("- ").append(pid).append(" [").append(p.status).append("] ").append(p.title).append("\n")
                val summary = KanbanOps.latestSummary(db, pid)
                if (!summary.isNullOrBlank()) sb.append("  Summary: ").append(summary).append("\n")
                if (!p.result.isNullOrBlank()) sb.append("  Result: ").append(p.result).append("\n")
            }
        }
        val runs = KanbanOps.listRuns(db, taskId)
        if (runs.size > 1 || (runs.size == 1 && runs[0].endedAt != null)) {
            sb.append("\n### Prior attempts\n")
            for (run in runs) {
                sb.append("- run ").append(run.id).append(" [").append(run.status)
                    .append(run.outcome?.let { "/$it" } ?: "").append("]")
                if (!run.summary.isNullOrBlank()) sb.append(" — ").append(run.summary)
                if (!run.error.isNullOrBlank()) sb.append(" (error: ").append(run.error).append(")")
                sb.append("\n")
            }
        }
        val comments = KanbanOps.listComments(db, taskId)
        if (comments.isNotEmpty()) {
            sb.append("\n### Comments\n")
            for (c in comments) {
                sb.append("- ").append(c.author).append(": ").append(c.body).append("\n")
            }
        }
        val attachments = KanbanOps.listAttachments(db, taskId)
        if (attachments.isNotEmpty()) {
            sb.append("\n### Attachments\n")
            for (a in attachments) {
                sb.append("- ").append(a.filename).append(" (").append(a.storedPath).append(")\n")
            }
        }
        return sb.toString().trimEnd()
    }

    /** Attachment blob ka collision-free path (asal `_collision_free_path`). */
    fun collisionFreePath(dir: File, safeName: String): File {
        var candidate = File(dir, safeName)
        if (!candidate.exists()) return candidate
        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val ext = if (dot > 0) safeName.substring(dot) else ""
        var n = 2
        while (candidate.exists()) {
            candidate = File(dir, "$stem-$n$ext")
            n++
        }
        return candidate
    }

    /** Task fields jo show/list natijo me jate hain (asal _TASK_FIELDS ka saar). */
    fun taskFields(task: Task): Map<String, Any?> = KanbanTasks.taskToDict(task)
}
