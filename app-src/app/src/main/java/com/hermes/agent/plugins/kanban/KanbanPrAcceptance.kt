package com.hermes.agent.plugins.kanban

import com.hermes.agent.plugins.kanban.KanbanJson.Value

/**
 * Kanban PR acceptance — PARITY_LIST §12 (Kanban board system).
 *
 * Asal roop: `hermes_cli/kanban_pr_acceptance.py` +
 * `hermes_cli/kanban_pr_acceptance_store.py`. Ek task ka
 * `completion_contract` ya toh `local-only` hai, ya `OWNER/REPO`,
 * ya ek pakki GitHub PR URL — completion tabhi pakki jab PR ke
 * required checks usi head SHA par success hon.
 *
 * Android roop: asal `gh` CLI subprocess chalata hai; yaha [GhApi]
 * seam hai. Koi gh binary / login na ho toh seam
 * [GateAuthException] ya koi aur error phenkta hai aur receipt
 * imaandari se `auth`/`infra` classification ke saath wapas aata
 * hai — jhooti success kabhi nahi. Receipt ka aakaar asal jaisa hi
 * hai; store wala hissa (prepare/record) [KanbanLifecycle] ke
 * complete ke saath wiring par judta hai.
 */
object KanbanPrAcceptance {

    class GateAuthException(message: String) : RuntimeException(message)

    /**
     * GitHub saboot ka seam — asal `_api` (gh CLI) ke calls.
     * Har method parsed JSON (`KanbanJson.Value`) lautata hai;
     * pagination seam ke andar hai.
     */
    interface GhApi {
        /** GraphQL: repository -> pullRequest(headRefOid, baseRefName, state, baseRef.branchProtectionRule...). Null = repo dikha hi nahi. */
        fun pullRequestGraphql(owner: String, name: String, number: Long): Value?
        /** Branch rules (saari pages mili hui soochi). */
        fun branchRules(repo: String, branch: String): List<Value>
        /** Latest check-runs + total_count. */
        fun checkRuns(repo: String, sha: String): Pair<List<Value>, Long>
        /** Commit statuses (saari pages). */
        fun commitStatuses(repo: String, sha: String): List<Value>
        /** REST PR: head.sha / base.ref / state / merged. */
        fun pullRequestRest(repo: String, number: Long): Value
    }

    private val REPO_RE = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
    private val PR_RE = Regex("https://github\\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)/pull/([1-9][0-9]*)")
    private val SHA_RE = Regex("[0-9a-f]{40}")

    const val RECOVERY: String =
        "Fix required failures, rerun infrastructure checks or wait, then retry completion. " +
            "Use kanban_block if human input is needed; receipts remain on the task event log."

    /** Asal `validate_contract`: None/local-only -> "local-only"; OWNER/REPO ya PR URL waisa hi; warna error. */
    fun validateContract(value: String?): String {
        if (value == null || value == "local-only") return "local-only"
        if (REPO_RE.matches(value) || PR_RE.matches(value)) return value
        throw IllegalArgumentException(
            "completion_contract must be local-only, OWNER/REPO, or an exact GitHub PR URL"
        )
    }

    /** PR URL se (repo, number); na mile toh null. */
    fun parsePrUrl(url: String?): Pair<String, Long>? {
        if (url == null) return null
        val m = PR_RE.matchEntire(url) ?: return null
        return m.groupValues[1] to m.groupValues[2].toLong()
    }

    /** Asal `_classify`: ek check/status ko classification do. */
    fun classifyCheck(check: Value.Obj, sha: String, outcome: String?, isRun: Boolean): String {
        val checkSha = str(check, "head_sha") ?: str(check, "sha")
        if (checkSha != sha) return "stale"
        if (isRun && str(check, "status") != "completed") return "pending"
        return when (outcome) {
            "success" -> "success"
            "failure" -> "failure"
            "error" -> "infra"
            "pending" -> "pending"
            else -> "infra"
        }
    }

    // ---- store (asal kanban_pr_acceptance_store.py) ----

    /** Store seam: complete_task ke aas-paas ki teen statements + event. */
    interface AcceptanceStoreDb {
        fun <T> writeTxn(block: () -> T): T
        /** (current_run_id, status, completion_contract) ya null jab task na ho. */
        fun acceptanceSnapshot(taskId: String): Triple<Long?, String?, String?>?
        fun taskAssignee(taskId: String): String?
        fun setCompletionContract(taskId: String, contract: String)
        fun setLastFailureError(taskId: String, error: String)
        fun appendAcceptanceEvent(taskId: String, runId: Long?, receiptJson: String, nowSec: Long)
    }

    /** prepare ka natija: snapshot + receipt (record ke liye rakha jata hai). */
    data class PreparedAcceptance(
        val snapshot: Triple<Long?, String?, String?>,
        val receipt: LinkedHashMap<String, Any?>
    )

    /**
     * Asal `prepare_acceptance`: contract na ho / local-only ho toh
     * null (gate nahi); task na mile ya status/run na mile toh false
     * ke badle yaha null-vs-prepared me farak — caller teen haalat
     * chahta hai toh [prepareAcceptanceRaw] dekho.
     */
    fun prepareAcceptance(
        db: AcceptanceStoreDb,
        gh: GhApi,
        taskId: String,
        expectedRunId: Long?,
        metadata: Map<String, Any?>?,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): PreparedAcceptance? = when (val raw = prepareAcceptanceRaw(db, gh, taskId, expectedRunId, metadata, nowSec)) {
        is PrepareResult.Prepared -> raw.prepared
        else -> null
    }

    sealed interface PrepareResult {
        object TaskMissingOrMismatch : PrepareResult
        object NoGate : PrepareResult
        data class Prepared(val prepared: PreparedAcceptance) : PrepareResult
    }

    /** Asal `prepare_acceptance` ki teenon haalatein alag-alag. */
    fun prepareAcceptanceRaw(
        db: AcceptanceStoreDb,
        gh: GhApi,
        taskId: String,
        expectedRunId: Long?,
        metadata: Map<String, Any?>?,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): PrepareResult {
        var snapshot = db.acceptanceSnapshot(taskId) ?: return PrepareResult.TaskMissingOrMismatch
        val contract0 = snapshot.third
        if (contract0.isNullOrEmpty() || contract0 == "local-only") return PrepareResult.NoGate
        val status = snapshot.second
        if (status !in setOf("running", "ready", "blocked", "review")) return PrepareResult.TaskMissingOrMismatch
        if (expectedRunId != null && snapshot.first != expectedRunId) return PrepareResult.TaskMissingOrMismatch
        var contract = contract0
        val publishedPr = metadata?.get("published_pr") as? String
        val match = parsePrUrl(publishedPr)
        // Publication ek baar bandhta hai — retry PR nahi badal sakta.
        if (match != null && contract == match.first) {
            val bound = db.writeTxn {
                if (db.acceptanceSnapshot(taskId) != snapshot) return@writeTxn false
                db.setCompletionContract(taskId, publishedPr!!)
                true
            }
            if (!bound) return PrepareResult.TaskMissingOrMismatch
            snapshot = Triple(snapshot.first, snapshot.second, publishedPr)
            contract = publishedPr!!
        }
        val assignee = db.taskAssignee(taskId)
        val receipt = collectAcceptance(gh, contract, publishedPr, assignee)
        return PrepareResult.Prepared(PreparedAcceptance(snapshot, receipt))
    }

    /**
     * Asal `record_acceptance`: complete ke write txn ke andar,
     * terminal UPDATE se pehle. Snapshot badal gaya ho toh false;
     * receipt event par likha jata hai; ok na ho toh
     * last_failure_error par wajah.
     */
    fun recordAcceptance(
        db: AcceptanceStoreDb,
        taskId: String,
        prepared: PreparedAcceptance,
        nowSec: Long = System.currentTimeMillis() / 1000
    ): Boolean {
        if (db.acceptanceSnapshot(taskId) != prepared.snapshot) return false
        db.appendAcceptanceEvent(
            taskId, prepared.snapshot.first,
            KanbanJson.dumpsCompact(prepared.receipt), nowSec
        )
        val ok = prepared.receipt["ok"] == true
        if (!ok) {
            val detail = "PR acceptance ${prepared.receipt["classification"]}: " +
                "${prepared.receipt["detail"] ?: ""} ${prepared.receipt["recovery"] ?: ""}"
            db.setLastFailureError(taskId, detail)
        }
        return ok
    }

    private fun str(obj: Value.Obj, key: String): String? =
        (obj.entries[key] as? Value.Str)?.s

    private fun objOf(v: Value?): Value.Obj? = v as? Value.Obj
    private fun arrOf(v: Value?): List<Value> = (v as? Value.Arr)?.items ?: emptyList()

    /**
     * Asal `collect_acceptance`: receipt map lautata hai
     * (ok/classification/head_sha/pr_url/checks/...). Gh seam ki
     * galtiyan classification me badal jati hain, exception nahi
     * banti — asal jaisa hi.
     */
    fun collectAcceptance(
        gh: GhApi,
        contract: String,
        publishedPr: String?,
        assignee: String? = null
    ): LinkedHashMap<String, Any?> {
        val receipt = linkedMapOf<String, Any?>(
            "ok" to false,
            "classification" to "missing",
            "head_sha" to null,
            "pr_url" to publishedPr,
            "checks" to mutableListOf<Map<String, Any?>>(),
            "recovery" to RECOVERY
        )
        @Suppress("UNCHECKED_CAST")
        val checks = receipt["checks"] as MutableList<Map<String, Any?>>
        try {
            val declared = parsePrUrl(contract)
            val url = if (declared != null) contract else publishedPr
            val match = parsePrUrl(url)
            if (match == null ||
                (declared == null && match.first != contract) ||
                (declared != null && publishedPr != null && publishedPr != contract)
            ) {
                receipt["detail"] = "Supply metadata.published_pr matching the persisted completion contract."
                return receipt
            }
            val (repo, number) = match
            receipt["pr_url"] = url
            val (owner, name) = repo.split("/", limit = 2)
            val repository = gh.pullRequestGraphql(owner, name, number)
                ?: throw GateAuthException("HTTP 404 on graphql $repo")
            val repoObj = objOf(repository) ?: throw GateAuthException("HTTP 404 on graphql $repo")
            val pr = objOf(repoObj.entries["pullRequest"])
                ?: throw IllegalStateException("pullRequest missing")
            val sha = str(pr, "headRefOid") ?: throw IllegalStateException("headRefOid missing")
            val branch = str(pr, "baseRefName") ?: throw IllegalStateException("baseRefName missing")
            receipt["head_sha"] = sha
            val state = str(pr, "state")
            if (!SHA_RE.matches(sha) || (state != "OPEN" && state != "MERGED")) {
                throw IllegalStateException("PR is closed or current head is unavailable")
            }
            val required = linkedSetOf<Pair<String, Long?>>()
            val protection = objOf(objOf(pr.entries["baseRef"])?.entries?.get("branchProtectionRule"))
            if (protection != null) {
                for (r in arrOf(protection.entries["requiredStatusChecks"])) {
                    val ro = objOf(r) ?: continue
                    val ctx = str(ro, "context") ?: continue
                    val appId = (objOf(ro.entries["app"])?.entries?.get("databaseId") as? Value.Num)?.raw?.toLongOrNull()
                    required.add(ctx to appId)
                }
            }
            for (rule in gh.branchRules(repo, branch)) {
                val ro = objOf(rule) ?: continue
                if (str(ro, "type") != "required_status_checks") continue
                val params = objOf(ro.entries["parameters"]) ?: continue
                for (r in arrOf(params.entries["requiredStatusChecks"])) {
                    val rro = objOf(r) ?: continue
                    val ctx = str(rro, "context") ?: continue
                    val appId = (rro.entries["integration_id"] as? Value.Num)?.raw?.toLongOrNull()
                    required.add(ctx to appId)
                }
            }
            receipt["required"] = required.sortedBy { it.toString() }.map {
                mapOf("context" to it.first, "app_id" to it.second)
            }
            if (required.isEmpty()) {
                receipt["detail"] =
                    "No repository-required checks are configured; explicitly use a local-only contract for non-CI tasks."
                return receipt
            }
            val (runs, totalCount) = gh.checkRuns(repo, sha)
            if (runs.mapNotNull { objOf(it)?.let { o -> (o.entries["id"] as? Value.Num)?.raw } }.toSet().size.toLong() != totalCount) {
                throw IllegalStateException("Incomplete check-run pagination")
            }
            val statuses = gh.commitStatuses(repo, sha)
            val outcomes = mutableListOf<String>()
            for ((context, appId) in required.sortedBy { it.toString() }) {
                val matching = runs.mapNotNull { objOf(it) }.filter { run ->
                    str(run, "name") == context &&
                        (appId == null || appId == -1L ||
                            (objOf(run.entries["app"])?.entries?.get("id") as? Value.Num)?.raw?.toLongOrNull() == appId)
                }
                val legacy = if (appId == null || appId == -1L) {
                    statuses.mapNotNull { objOf(it) }.filter { str(it, "context") == context }
                        .maxByOrNull { (it.entries["id"] as? Value.Num)?.raw?.toLongOrNull() ?: 0L }
                } else null
                val selected = matching + listOfNotNull(legacy)
                if (selected.isEmpty()) {
                    outcomes.add("missing")
                    checks.add(mapOf("name" to context, "classification" to "missing", "head_sha" to sha))
                }
                for (check in selected) {
                    val isRun = check.entries.containsKey("conclusion")
                    val outcome = if (isRun) str(check, "conclusion") else str(check, "state")
                    val classification = classifyCheck(check, sha, outcome, isRun)
                    outcomes.add(classification)
                    checks.add(
                        linkedMapOf(
                            "name" to context,
                            "id" to (check.entries["id"] as? Value.Num)?.raw?.toLongOrNull(),
                            "url" to (str(check, "html_url") ?: str(check, "target_url")),
                            "head_sha" to (str(check, "head_sha") ?: str(check, "sha")),
                            "classification" to classification,
                            "conclusion" to outcome
                        )
                    )
                }
            }
            // Saboot ikattha karte-karte head/base badal jaye toh purana saboot nahi chalega.
            val current = objOf(gh.pullRequestRest(repo, number))
                ?: throw IllegalStateException("PR missing on re-read")
            val curHead = objOf(current.entries["head"])?.let { str(it, "sha") }
            val curBase = objOf(current.entries["base"])?.let { str(it, "ref") }
            val curState = str(current, "state")
            val curMerged = (current.entries["merged"] as? Value.Bool)?.b == true
            if (curHead != sha || curBase != branch || (curState == "closed" && !curMerged)) {
                receipt["classification"] = "stale"
                receipt["detail"] = "PR head/base changed while collecting evidence; retry."
                return receipt
            }
            val classification = outcomes.firstOrNull { it != "success" }
                ?: if (outcomes.isEmpty()) "missing" else "success"
            receipt["classification"] = classification
            receipt["ok"] = classification == "success"
            return receipt
        } catch (e: GateAuthException) {
            val login = if (assignee != null) "assignee profile '$assignee''s gh login" else "the ambient gh login"
            receipt["classification"] = "auth"
            receipt["detail"] =
                "GitHub refused the acceptance read (${e.message}) as $login; " +
                    "fix that profile's GitHub credentials/access to the repository, then retry completion."
            return receipt
        } catch (e: Exception) {
            receipt["classification"] = "infra"
            receipt["detail"] =
                "GitHub acceptance evidence unavailable or incomplete; check gh authentication/API access and retry."
            return receipt
        }
    }
}
