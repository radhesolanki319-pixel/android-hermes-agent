package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanTasks.Event
import com.hermes.agent.plugins.kanban.KanbanTasks.Run
import com.hermes.agent.plugins.kanban.KanbanTasks.Task

/**
 * Kanban diagnostics — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_diagnostics.py`. Board ke har task
 * par niyam (rules) chalakar operator ke liye chetaavniyaan:
 * baar-baar failures, crashes, atka hua blocked, block-unblock
 * cycle, ready me fasa hua task, hallucinated cards, review
 * deadlock, open parents ke saath running, phantom prose refs,
 * triage aux unavailable.
 *
 * Shudh tark hai — task/events/runs data par chalta hai, DB nahi
 * chhuta. Ek toota rule baaki ko nahi rokta (asal jaisa: rule ki
 * exception chup-chaap chhod di jati hai). Natija: critical pehle,
 * phir error, phir warning; barabari par sabse naya lastSeenAt.
 */
object KanbanDiagnostics {

    val SEVERITY_ORDER: List<String> = listOf("warning", "error", "critical")

    /** Asal `severity_at_or_above`. */
    fun severityAtOrAbove(severity: String?, threshold: String?): Boolean {
        if (threshold == null) return true
        if (severity !in SEVERITY_ORDER || threshold !in SEVERITY_ORDER) return false
        return SEVERITY_ORDER.indexOf(severity) >= SEVERITY_ORDER.indexOf(threshold)
    }

    data class DiagnosticAction(
        val kind: String,
        val label: String,
        val command: String? = null,
        val suggested: Boolean = false
    ) {
        fun toDict(): Map<String, Any?> = linkedMapOf(
            "kind" to kind, "label" to label, "command" to command, "suggested" to suggested
        )
    }

    data class Diagnostic(
        val kind: String,
        val severity: String,
        val title: String,
        val detail: String,
        val actions: List<DiagnosticAction> = emptyList(),
        val firstSeenAt: Long? = null,
        val lastSeenAt: Long? = null,
        val count: Int = 1,
        val data: Map<String, Any?> = emptyMap()
    ) {
        fun toDict(): Map<String, Any?> = linkedMapOf(
            "kind" to kind,
            "severity" to severity,
            "title" to title,
            "detail" to detail,
            "actions" to actions.map { it.toDict() },
            "first_seen_at" to firstSeenAt,
            "last_seen_at" to lastSeenAt,
            "count" to count,
            "data" to data
        )
    }

    /** Graph sandarbh (asal cfg["_graph"]): parents/children ki (id, status) soochi. */
    data class GraphContext(
        val parents: List<Pair<String, String>> = emptyList(),
        val children: List<Pair<String, String>> = emptyList()
    )

    val DEFAULT_CONFIG: Map<String, Any?> = linkedMapOf(
        "failure_threshold" to 3,
        "crash_threshold" to 2,
        "blocked_stale_hours" to 24.0,
        "block_cycle_threshold" to 3,
        "block_cycle_window_seconds" to 86400.0,
        "stranded_threshold_seconds" to 1800.0
    )

    private fun positiveInt(value: Any?, default: Int): Int {
        val n = (value as? Number)?.toInt() ?: default
        return if (n >= 1) n else default
    }

    private fun payloadOf(ev: Event): Map<String, Any?> {
        val payload = ev.payload ?: return emptyMap()
        return KanbanGraph.jsonDict(KanbanJson.dumpsCompact(payload))
    }

    private fun latestEventTs(events: List<Event>, kinds: Set<String>): Long =
        events.filter { it.kind in kinds }.maxOfOrNull { it.createdAt } ?: 0L

    private fun cliHint(label: String, command: String, suggested: Boolean = false) =
        DiagnosticAction(kind = "cli", label = label, command = command, suggested = suggested)

    // ---- rules ----

    /** Asal `_active_hallucination_events`: naye completion/edit ke baad purani hits saaf. */
    private fun activeHallucinationEvents(events: List<Event>, kind: String): List<Event> {
        var lastClear = 0L
        for (ev in events) {
            if (ev.kind == "completed" || ev.kind == "edited") {
                if (ev.id > lastClear) lastClear = ev.id
            }
        }
        return events.filter { it.kind == kind && it.id > lastClear }
    }

    private fun ruleHallucinatedCards(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        val hits = activeHallucinationEvents(events, "completion_blocked_hallucination")
        if (hits.isEmpty()) return emptyList()
        val phantom = mutableListOf<String>()
        for (ev in hits) {
            val p = payloadOf(ev)
            (p["phantom_cards"] as? List<*>)?.forEach { if (it is String) phantom.add(it) }
        }
        val first = hits.first()
        val last = hits.last()
        return listOf(
            Diagnostic(
                kind = "hallucinated_cards", severity = "error",
                title = "Completion blocked: worker cited cards that do not exist",
                detail = "A worker tried to complete this task citing created_cards that are not on " +
                    "the board (${phantom.joinToString(", ")}). The completion was refused. Check the " +
                    "worker's summary and either create the cards for real or complete without them.",
                actions = listOf(
                    DiagnosticAction(kind = "comment", label = "Add a comment explaining what to do", suggested = true)
                ),
                firstSeenAt = first.createdAt, lastSeenAt = last.createdAt,
                count = hits.size,
                data = mapOf("phantom_cards" to phantom)
            )
        )
    }

    private fun ruleProsePhantomRefs(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        val hits = activeHallucinationEvents(events, "prose_phantom_refs")
        if (hits.isEmpty()) return emptyList()
        val ids = mutableListOf<String>()
        for (ev in hits) {
            val p = payloadOf(ev)
            (p["phantom_ids"] as? List<*>)?.forEach { if (it is String && it !in ids) ids.add(it) }
            (p["refs"] as? List<*>)?.forEach { if (it is String && it !in ids) ids.add(it) }
        }
        val last = hits.last()
        return listOf(
            Diagnostic(
                kind = "prose_phantom_refs", severity = "warning",
                title = "Completion text cites task ids that do not exist",
                detail = "The completion summary/result mentions task ids (${ids.joinToString(", ")}) " +
                    "that are not on this board. The completion itself was accepted; treat those " +
                    "references as unverified.",
                firstSeenAt = hits.first().createdAt, lastSeenAt = last.createdAt,
                count = hits.size,
                data = mapOf("phantom_ids" to ids)
            )
        )
    }

    private fun failureThreshold(cfg: Map<String, Any?>): Any? =
        cfg["failure_threshold"] ?: cfg["spawn_failure_threshold"] ?: 3

    private fun ruleRepeatedFailures(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        val threshold = positiveInt(failureThreshold(cfg), 3)
        val failureLimit = positiveInt(cfg["failure_limit"], threshold)
        val failures = task.consecutiveFailures
        // Breaker pehle hi trip ho chuka ho (gave_up sabse nayi lifecycle
        // ghatna) toh ek bhi failure operator ke liye kaafi hai.
        val terminalTrip = events.lastOrNull {
            it.kind in setOf("gave_up", "blocked", "unblocked", "completed")
        }?.kind == "gave_up"
        if (!terminalTrip && failures < threshold) return emptyList()
        if (terminalTrip && failures == 0L && !events.any { it.kind == "gave_up" }) return emptyList()
        val severity = if (failures >= threshold * 2) "critical" else "error"
        val lastErr = task.lastFailureError
        return listOf(
            Diagnostic(
                kind = "repeated_failures", severity = severity,
                title = "Task has failed $failures time(s) in a row",
                detail = "consecutive_failures=$failures (threshold $threshold, breaker limit $failureLimit)." +
                    (if (lastErr != null) " Last error: ${lastErr.take(300)}" else "") +
                    " The dispatcher will stop retrying once the breaker trips; reassign, fix the " +
                    "cause, or archive the card.",
                actions = listOf(cliHint("Inspect the worker log", "hermes kanban log ${task.id}", suggested = true)),
                firstSeenAt = task.createdAt, lastSeenAt = now,
                count = failures.toInt(),
                data = mapOf(
                    "consecutive_failures" to failures,
                    "failure_threshold" to threshold,
                    "last_failure_error" to lastErr
                )
            )
        )
    }

    private fun ruleRepeatedCrashes(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        // repeated_failures pehle hi bol raha ho toh crashes alag se nahi.
        if (task.consecutiveFailures >= positiveInt(failureThreshold(cfg), 3)) return emptyList()
        val threshold = positiveInt(cfg["crash_threshold"], 2)
        var consecutive = 0
        for (run in runs.sortedByDescending { it.id }) {
            if (run.outcome == "crashed" || run.status == "crashed") consecutive++ else break
        }
        if (consecutive < threshold) return emptyList()
        val severity = if (consecutive >= threshold * 2) "critical" else "error"
        return listOf(
            Diagnostic(
                kind = "repeated_crashes", severity = severity,
                title = "Worker crashed $consecutive time(s) in a row",
                detail = "The last $consecutive runs of this task ended in a crash (worker process " +
                    "gone). Check the worker log for a stack trace or resource limit.",
                actions = listOf(cliHint("Inspect the worker log", "hermes kanban log ${task.id}", suggested = true)),
                firstSeenAt = task.createdAt, lastSeenAt = now,
                count = consecutive,
                data = mapOf("consecutive_crashes" to consecutive, "crash_threshold" to threshold)
            )
        )
    }

    private fun ruleReviewDependencyDeadlock(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>, graph: GraphContext?): List<Diagnostic> {
        if (task.status != "blocked") return emptyList()
        val latestBlock = events.lastOrNull { it.kind == "blocked" } ?: return emptyList()
        val reason = (payloadOf(latestBlock)["reason"] as? String ?: "").trim()
        if (!reason.lowercase().startsWith("review-required:")) return emptyList()
        if (graph == null) return emptyList()
        val waitingChildren = graph.children.filter { it.second == "todo" }
        if (waitingChildren.isEmpty()) return emptyList()
        val childIds = waitingChildren.map { it.first }
        val actions = mutableListOf<DiagnosticAction>()
        actions.add(cliHint("Complete the finished implementation phase", "hermes kanban complete ${task.id}", suggested = true))
        if (childIds.isNotEmpty()) {
            actions.add(cliHint("Or unlink the incorrectly gated reviewer", "hermes kanban unlink ${task.id} ${childIds[0]}"))
        }
        val blockedAt = if (latestBlock.createdAt != 0L) latestBlock.createdAt else now
        return listOf(
            Diagnostic(
                kind = "review_dependency_deadlock", severity = "error",
                title = "Review handoff blocks ${childIds.size} dependent task(s)",
                detail = "This implementation is sticky-blocked for review while its downstream task(s) require " +
                    "the implementation to be done or archived before they can run. Complete the finished " +
                    "phase, unlink the incorrect dependency, or migrate this workflow to the first-class " +
                    "review lifecycle.",
                actions = actions,
                firstSeenAt = blockedAt, lastSeenAt = blockedAt,
                count = childIds.size,
                data = mapOf(
                    "blocked_parent_id" to task.id,
                    "waiting_child_ids" to childIds,
                    "block_reason" to reason
                )
            )
        )
    }

    private fun ruleRunningWithOpenParents(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>, graph: GraphContext?): List<Diagnostic> {
        if (task.status != "running") return emptyList()
        if (graph == null) return emptyList()
        val openParents = graph.parents.filter { it.second != "done" && it.second != "archived" }
        if (openParents.isEmpty()) return emptyList()
        val parentIds = openParents.map { it.first }
        val seenAt = task.startedAt ?: now
        return listOf(
            Diagnostic(
                kind = "running_with_open_parents", severity = "warning",
                title = "Running while ${parentIds.size} parent(s) are not done",
                detail = "This card is running concurrently with a parent it declares a dependency on, so the " +
                    "parent's work is not serialised ahead of it and completion will be refused until every " +
                    "parent is done or archived. Finish the parent, or unlink the edge if it was never meant " +
                    "to gate this run.",
                actions = listOf(cliHint("Unlink the parent that should not gate this run", "hermes kanban unlink ${parentIds[0]} ${task.id}")),
                firstSeenAt = seenAt, lastSeenAt = now,
                count = parentIds.size,
                data = mapOf("open_parents" to openParents.map { mapOf("id" to it.first, "status" to it.second) })
            )
        )
    }

    private fun ruleStuckInBlocked(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        val hours = (cfg["blocked_stale_hours"] as? Number)?.toDouble() ?: 24.0
        if (task.status != "blocked") return emptyList()
        val lastBlockedTs = latestEventTs(events, setOf("blocked"))
        if (lastBlockedTs == 0L) return emptyList()
        val ageHours = (now - lastBlockedTs) / 3600.0
        if (ageHours < hours) return emptyList()
        if (events.any { (it.kind == "commented" || it.kind == "unblocked") && it.createdAt > lastBlockedTs }) {
            return emptyList()
        }
        return listOf(
            Diagnostic(
                kind = "stuck_in_blocked", severity = "warning",
                title = "Task has been blocked for ${ageHours.toInt()}h",
                detail = "This task transitioned to blocked ${ageHours.toInt()}h ago and has had no comments or " +
                    "unblock attempts since. Blocked tasks are waiting for human input — check the block " +
                    "reason and either unblock with feedback or answer with a comment.",
                actions = listOf(DiagnosticAction(kind = "comment", label = "Add a comment / unblock the task", suggested = true)),
                firstSeenAt = lastBlockedTs, lastSeenAt = lastBlockedTs,
                count = 1,
                data = mapOf("blocked_at" to lastBlockedTs, "age_hours" to Math.round(ageHours * 10) / 10.0)
            )
        )
    }

    private fun ruleBlockUnblockCycling(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        val threshold = positiveInt(cfg["block_cycle_threshold"], 3)
        val windowSeconds = (cfg["block_cycle_window_seconds"] as? Number)?.toDouble() ?: 86400.0
        val cutoff = now - windowSeconds.toLong()
        var cycles = 0
        var seenUnblock = false
        var initialBlockedTs = 0L
        var lastCycleBlockedTs = 0L
        for (ev in events) {
            if (ev.createdAt < cutoff) continue
            when (ev.kind) {
                "blocked" -> {
                    if (initialBlockedTs == 0L) initialBlockedTs = ev.createdAt
                    if (seenUnblock) {
                        cycles++
                        lastCycleBlockedTs = ev.createdAt
                        seenUnblock = false
                    }
                }
                "unblocked" -> seenUnblock = true
            }
        }
        if (cycles < threshold) return emptyList()
        return listOf(
            Diagnostic(
                kind = "block_unblock_cycling", severity = "warning",
                title = "Task block→unblock cycled ${cycles}x in ${(windowSeconds / 3600).toInt()}h",
                detail = "This task has been blocked $cycles times after being unblocked, suggesting the " +
                    "unblock is not addressing the root cause and the worker keeps hitting the same wall. " +
                    "Review the block reasons in the event history; a different intervention (reassign, " +
                    "change scope, archive) may be needed.",
                actions = listOf(cliHint("Check block reasons: hermes kanban events ${task.id}", "hermes kanban events ${task.id}", suggested = true)),
                firstSeenAt = if (initialBlockedTs != 0L) initialBlockedTs else now,
                lastSeenAt = if (lastCycleBlockedTs != 0L) lastCycleBlockedTs else now,
                count = cycles,
                data = mapOf("cycles" to cycles, "window_seconds" to windowSeconds.toLong())
            )
        )
    }

    private fun ruleStrandedInReady(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        val thresholdSeconds = (cfg["stranded_threshold_seconds"] as? Number)?.toDouble() ?: 1800.0
        if (task.status != "ready") return emptyList()
        if (!task.claimLock.isNullOrEmpty()) return emptyList()
        val assignee = task.assignee ?: ""
        if (assignee.isBlank()) return emptyList()
        var readySince = 0L
        for (ev in events) {
            val p = payloadOf(ev)
            val landed = when (ev.kind) {
                "promoted", "created", "unblocked", "reclaimed" -> true
                else -> p["status"] == "ready"
            }
            if (landed) readySince = ev.createdAt
        }
        if (readySince == 0L) readySince = task.createdAt
        val age = now - readySince
        if (age < thresholdSeconds) return emptyList()
        return listOf(
            Diagnostic(
                kind = "stranded_in_ready", severity = "warning",
                title = "Task has been ready and unclaimed for ${age / 60} min",
                detail = "This task is assigned to '$assignee' but no worker has claimed it for " +
                    "${age / 60} minutes. The assignee may be a typo, a deleted profile, or a worker " +
                    "pool that is down. Reassign it or check the dispatcher.",
                actions = listOf(cliHint("Reassign the task", "hermes kanban assign ${task.id} <profile>", suggested = true)),
                firstSeenAt = readySince, lastSeenAt = now,
                count = 1,
                data = mapOf("ready_since" to readySince, "age_seconds" to age, "assignee" to assignee)
            )
        )
    }

    private fun ruleTriageAuxUnavailable(task: Task, events: List<Event>, runs: List<Run>, now: Long, cfg: Map<String, Any?>): List<Diagnostic> {
        if (task.status != "triage") return emptyList()
        val status = triageAuxStatus(cfg["raw_config"] as? Map<*, *>) ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        val st = status as Map<String, Any?>
        val autoDecompose = st["auto_decompose"] == true
        val anyExplicit = st["decomposer_explicit"] == true || st["specifier_explicit"] == true
        val mainVisible = st["main_model_visible"] == true
        if (!autoDecompose || anyExplicit || mainVisible) return emptyList()
        return listOf(
            Diagnostic(
                kind = "triage_aux_unavailable", severity = "warning",
                title = "Triage task cannot be auto-specified: no auxiliary model is configured",
                detail = "Auto-decompose is on, but neither the decomposer nor the specifier slot is " +
                    "explicitly configured and no main model is visible to fall back to. This card " +
                    "will sit in triage until it is specified by hand or an auxiliary model is set.",
                actions = listOf(
                    DiagnosticAction(kind = "comment", label = "Specify the task by hand", suggested = true)
                ),
                firstSeenAt = task.createdAt, lastSeenAt = now,
                count = 1,
                data = mapOf("triage_aux_status" to st)
            )
        )
    }

    // ---- aux status (asal triage_aux_status) ----

    private fun auxSlotExplicit(slot: Any?): Boolean {
        if (slot !is Map<*, *>) return false
        val provider = (slot["provider"] as? String ?: "").trim().lowercase()
        if (provider.isNotEmpty() && provider != "auto") return true
        return listOf("model", "base_url", "api_key").any { (slot[it] as? String ?: "").isNotBlank() }
    }

    private fun mainModelVisible(rawConfig: Any?): Boolean {
        if (rawConfig !is Map<*, *>) return false
        val modelCfg = rawConfig["model"]
        if (modelCfg is Map<*, *>) {
            val provider = (modelCfg["provider"] as? String ?: "").trim()
            val model = ((modelCfg["default"] as? String) ?: (modelCfg["model"] as? String)
                ?: (modelCfg["name"] as? String) ?: "").trim()
            return provider.isNotEmpty() && model.isNotEmpty()
        }
        return (modelCfg as? String ?: "").isNotBlank()
    }

    /** Asal `triage_aux_status`: config sandarbh na ho toh null (khamosh). */
    fun triageAuxStatus(config: Map<*, *>?): Map<String, Any?>? {
        if (config == null) return null
        val explicit = config["triage_aux_status"]
        if (explicit is Map<*, *>) {
            @Suppress("UNCHECKED_CAST")
            return explicit as Map<String, Any?>
        }
        val aux = config["auxiliary"]
        val kanbanCfg = config["kanban"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        if (aux !is Map<*, *> && kanbanCfg.isEmpty() && !config.containsKey("model")) return null
        val auxMap = aux as? Map<*, *> ?: emptyMap<Any?, Any?>()
        return linkedMapOf(
            "auto_decompose" to if (kanbanCfg.containsKey("auto_decompose")) {
                kanbanCfg["auto_decompose"] == true
            } else true,
            "decomposer_explicit" to auxSlotExplicit(auxMap["kanban_decomposer"]),
            "specifier_explicit" to auxSlotExplicit(auxMap["triage_specifier"]),
            "main_model_visible" to mainModelVisible(config)
        )
    }

    // ---- entry point ----

    /**
     * Asal `compute_task_diagnostics`: saare rules; critical ->
     * error -> warning, barabari par naya lastSeenAt pehle.
     * `config` me DEFAULT_CONFIG ke override + chaaho toh
     * `raw_config` (poora app config) triage-aux rule ke liye.
     */
    fun computeTaskDiagnostics(
        task: Task,
        events: List<Event>,
        runs: List<Run>,
        nowSec: Long = System.currentTimeMillis() / 1000,
        config: Map<String, Any?>? = null,
        graph: GraphContext? = null
    ): List<Diagnostic> {
        val cfg = LinkedHashMap(DEFAULT_CONFIG)
        if (config != null) cfg.putAll(config)
        val out = mutableListOf<Diagnostic>()
        val rules: List<() -> List<Diagnostic>> = listOf(
            { ruleHallucinatedCards(task, events, runs, nowSec, cfg) },
            { ruleTriageAuxUnavailable(task, events, runs, nowSec, cfg) },
            { ruleProsePhantomRefs(task, events, runs, nowSec, cfg) },
            { ruleRepeatedFailures(task, events, runs, nowSec, cfg) },
            { ruleRepeatedCrashes(task, events, runs, nowSec, cfg) },
            { ruleReviewDependencyDeadlock(task, events, runs, nowSec, cfg, graph) },
            { ruleRunningWithOpenParents(task, events, runs, nowSec, cfg, graph) },
            { ruleStuckInBlocked(task, events, runs, nowSec, cfg) },
            { ruleBlockUnblockCycling(task, events, runs, nowSec, cfg) },
            { ruleStrandedInReady(task, events, runs, nowSec, cfg) }
        )
        for (rule in rules) {
            try {
                out.addAll(rule())
            } catch (e: Exception) {
                // Asal: toota rule poori board request nahi gira sakta.
            }
        }
        val severityIdx = SEVERITY_ORDER.withIndex().associate { (i, s) -> s to i }
        return out.sortedWith(
            compareByDescending<Diagnostic> { severityIdx[it.severity] ?: -1 }
                .thenByDescending { it.lastSeenAt ?: 0L }
        )
    }
}
