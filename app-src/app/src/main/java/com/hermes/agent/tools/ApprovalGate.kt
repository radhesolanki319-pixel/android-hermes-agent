package com.hermes.agent.tools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * ApprovalGate — khatarnak kaam se pehle user ki anumati
 * (FINAL_PLAN Kadam 5).
 *
 * Asal roop: `tools/approval.py` (gate flow + per-session state) +
 * `tools/approval_detection.py` (hardline/dangerous pattern tables) +
 * `tools/approval_floors.py` (pre-gate blocks) + `tools/approval_smart.py`
 * (guardian LLM) + `tools/approval_yolo.py` (per-session yolo) +
 * `tools/approval_gateway_wait.py` (blocking gateway wait).
 * Kotlin me yeh Android ka asal dialog/notification hoga — yeh class
 * sirf faisla + intezaar ka dhancha hai; dialog dikhana UI ka kaam hai
 * (Kadam 7 settings screen se judega; tab tak koi observer na ho toh
 * request timeout par **mana** hoti hai — kabhi khud se haan nahi).
 *
 * Teen darje (asal ke wahi):
 * - `ALLOWED` — seedha chalega (padhna, wapas lene layak kaam).
 * - `NEEDS_APPROVAL` — user ke haan ke bina nahi chalega.
 * - `BLOCKED` — kabhi nahi chalega (hardline), chahe yolo on ho.
 *
 * Approval ke roop (asal `approvals.mode`):
 * - `MANUAL` (default) — flagged kaam par human se poochho.
 * - `SMART` — pehle guardian LLM ([SmartApproval]) faisla kare:
 *   APPROVE → seedha chalega; DENY → human override kar sakta hai
 *   (sirf once/deny, kuch persist nahi); ESCALATE → normal human
 *   wait. Guardian ki har DENY denial breaker ki ginati badhati hai.
 * - `OFF` — bypass (yolo jaisa) — flagged kaam bina puche chalega.
 *   Hardline BLOCKED par tab bhi lagu nahi hoga.
 *
 * Yolo mode asal me import-time par freeze hota hai (env se) taaki
 * process ke andar koi skill use badal kar gate se bach na sake
 * (approval.py ka comment) — yaha global [yoloMode] wahi frozen
 * roop hai, aur har session ka apna toggle [sessionYolo] me hai
 * (persist `sessions.metadataJson` ka `yolo_mode` — YoloMode.kt).
 */
enum class ApprovalRisk {
    /** Seedha chalega. */
    ALLOWED,

    /** User ke haan ke bina nahi chalega. */
    NEEDS_APPROVAL,

    /** Kabhi nahi chalega — hardline (yolo se bhi nahi). */
    BLOCKED
}

/** Asal `approvals.mode` — 'manual' | 'smart' | 'off'. */
enum class ApprovalMode {
    MANUAL,
    SMART,
    OFF
}

/** Ek approval request ka natija — asal gate result dict ka roop. */
data class ApprovalOutcome(
    /** Kaam chal sakta hai. */
    val approved: Boolean,
    /** User ka faisla: "once"|"session"|"always"|"deny" (null = jawab nahi). */
    val choice: String? = null,
    /** `/deny <reason>` ka free-text reason. */
    val reason: String? = null,
    /** Jawab mile bina wait kyun khatm hua (interrupt/session end). */
    val cancelled: String? = null,
    /** Notify hi fail ho gaya (koi user tak pahuncha hi nahi). */
    val notifyFailed: Boolean = false,
    /** Guardian LLM ne approve kiya (human se poochha hi nahi). */
    val smartApproved: Boolean = false,
    /** Guardian LLM ne deny kiya (human override kar sakta tha). */
    val smartDenied: Boolean = false,
    /** Denial-breaker hard-stop text ("" jab trip na hua ho). */
    val breakerAddendum: String = ""
)

/** Khatarnak pattern ka match — asal me pattern_key == description hota hai. */
data class DangerousFinding(
    val patternKey: String,
    val description: String
)

data class ApprovalRequest(
    val id: String,
    val toolName: String,
    /** User ko dikhne wala ek-line bayan (kya hone wala hai). */
    val summary: String,
    val argsJson: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    /** Asal gateway queue ka session key. */
    val sessionKey: String = "",
    /** Terminal/execute_code command (ho toh). */
    val command: String? = null,
    /** Flagged hone ki wajah (pattern description). */
    val description: String? = null,
    /** Pattern key (== description, asal jaisa). */
    val patternKey: String = "",
    val patternKeys: List<String> = emptyList(),
    /** Guardian ne deny kiya — owner override sirf once/deny kar sakta hai. */
    val smartDenied: Boolean = false,
    /** Smart-denied na ho toh session/always persist kar sakte hain. */
    val allowPersistChoices: Boolean = true,
    /** Client ne prompt dekha. */
    val acknowledged: Boolean = false
)

class ApprovalGate(
    /** Guardian wait me interrupt check ke liye (HermesAgent bandhta hai). */
    interruptBus: InterruptBus? = null
) {
    /**
     * Gateway approval queue + blocking wait — asal
     * `approval_gateway_wait`. InterruptBus yaha se wait tak jata hai.
     */
    val gatewayWait: GatewayApprovalWait = GatewayApprovalWait()

    /**
     * Per-session yolo set + frozen flag — asal `approval_yolo` /
     * `approval.py` ka `_session_yolo`.
     */
    val sessionYolo: SessionYolo = SessionYolo()

    /** Smart-denial circuit breaker — asal `_denial_tally`. */
    val denialBreaker: DenialBreaker = DenialBreaker()

    /**
     * Yolo mode — on ho toh NEEDS_APPROVAL bhi bina puche chalega.
     * Default band. Hardline BLOCKED par iska koi asar nahi.
     * Yeh frozen/process-level roop hai (asal `--yolo`); per-session
     * toggle [sessionYolo] me hai.
     */
    @Volatile
    var yoloMode: Boolean = false
        set(value) {
            field = value
            sessionYolo.frozen = value
        }

    /**
     * Approval ka roop — asal `approvals.mode` (default manual).
     * UI §4 config ke saath aayega; tab tak manual.
     */
    @Volatile
    var approvalMode: ApprovalMode = ApprovalMode.MANUAL

    /**
     * Guardian LLM — asal `_smart_verdict`. Na ho toh SMART mode
     * bhi seedha human wait karta hai. HermesAgent bandhta hai
     * (turn ke session call ke saath).
     */
    @Volatile
    var smartApproval: SmartApproval? = null

    /** Session-yolo persist — HermesAgent bandhta hai (metadataJson). */
    var yoloPersist: ((sessionKey: String, enabled: Boolean) -> Unit)? = null

    /**
     * Permanent ("always") allowlist load/persist — asal
     * `load_permanent_allowlist` / `save_permanent_allowlist`.
     * HermesAgent bandhta hai (state_meta table). Na bandha ho toh
     * allowlist sirf memory me rehti hai.
     */
    var loadPermanentAllowlist: (suspend () -> Set<String>)? = null
    var persistPermanentAllowlist: ((Set<String>) -> Unit)? = null

    /**
     * Memory likhai par anumati — asal config `memory.write_approval`
     * default **false** hai (notes/memory-persona), isiliye yaha bhi
     * default band hai. On ho toh `memory` tool ka batch pehle is gate
     * se guzrega (MemoryTool se juda hai).
     */
    @Volatile
    var memoryWriteApprovalEnabled: Boolean = false

    private val _pendingRequests = MutableStateFlow<List<ApprovalRequest>>(emptyList())
    /** Abhi jawab ka intezaar karte requests — UI isi ko dekhega. */
    val pendingRequests: StateFlow<List<ApprovalRequest>> = _pendingRequests.asStateFlow()

    /** Is session ke liye session-bhar approve hue pattern keys. */
    private val sessionApproved = ConcurrentHashMap<String, MutableSet<String>>()

    /** Hamesha ke liye approve hue pattern keys (in-memory; persist callback se). */
    private val permanentApproved: MutableSet<String> =
        ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var permanentLoaded: Boolean = false

    /** InterruptBus — gateway wait tak pahunchta hai. */
    @Volatile
    var interruptBus: InterruptBus? = interruptBus
        set(value) {
            field = value
            gatewayWait.interruptBus = value
        }

    init {
        gatewayWait.interruptBus = interruptBus
        sessionYolo.frozen = yoloMode
    }

    companion object {
        /** Koi jawab na aaye toh itni der baad khud mana (5 minute — asal `approvals.timeout` 300s). */
        const val DEFAULT_TIMEOUT_MS: Long = 5 * 60 * 1000L

        /** Lagatar itni baar guardian-DENY par breaker trip (asal `denial_breaker_threshold` default 3). */
        const val DENIAL_BREAKER_LIMIT: Int = 3

        private val HARDLINE_PATTERNS = listOf(
            Regex("""(^|[;&|]\s*)(sudo\s+)?rm\s+(-[a-z]*r[a-z]*f|--recursive\s+--force)\s+/(?:\s|$|;)"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?rm\s+--no-preserve-root"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?(mkfs|dd)\b[^|]*\s+of=/dev/"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?(shutdown|reboot|poweroff|halt)\b"""),
            Regex("""\:\(\)\s*\{\s*\:\s*\|\s*\:\s*&\s*\}\s*;"""),
            Regex("""(^|[;&|]\s*)>\s*/dev/(sd|nvme|hd)[a-z0-9]*\b""")
        )

        /**
         * Dangerous patterns + description — asal
         * `approval_detection.DANGEROUS_PATTERNS` ki chhoti Kotlin
         * soochi (pattern_key == description, asal jaisa).
         */
        private val DANGEROUS_PATTERNS: List<Pair<Regex, String>> = listOf(
            Regex("""\b(curl|wget)\b[^|]*\|\s*(sh|bash)\b""") to
                "pipe remote content to shell",
            Regex("""\bchmod\s+(-r\s+)?777\b""") to
                "world/other-writable permissions",
            Regex("""\bgit\s+reset\s+--hard\b""") to
                "git reset --hard (destroys uncommitted changes)",
            Regex("""(^|[;&|]\s*)(sudo\s+)?(mv|cp|install)\b[^;&|]*(~|[$]home)/\.ssh""") to
                "copy/move file into sensitive credential/SSH/shell-rc path",
            Regex("""(^|[;&|]\s*)(sudo\s+)?(tee|sed\s+-i|cp|mv)\b[^;&|]*\.env\b""") to
                "overwrite project env/config file",
            Regex(""">\s*/etc/""") to
                "overwrite system config",
            Regex("""(^|[;&|]\s*)(sudo\s+)?chmod\s+(-r\s+)?(777|a\+rwx)\s+/""") to
                "world/other-writable permissions"
        )
    }

    /**
     * Is tool call ka darja batao — bina roke, sirf faisla.
     * `fileRoot` sandbox hai (FileSandbox) — uske bahar likhai BLOCKED.
     */
    fun classify(toolName: String, argsJson: String, fileRoot: java.io.File? = null): ApprovalRisk {
        return when (toolName) {
            "write_file", "patch" -> {
                val path = with(ToolJson) { parseArgs(argsJson).string("path") }
                if (path != null && fileRoot != null &&
                    FileSandbox.resolve(fileRoot, path) == null
                ) {
                    ApprovalRisk.BLOCKED
                } else {
                    ApprovalRisk.ALLOWED
                }
            }
            "memory" -> {
                val action = with(ToolJson) { parseArgs(argsJson).string("action") }
                if (memoryWriteApprovalEnabled && (action == "batch" || action == "add" ||
                            action == "replace" || action == "remove")
                ) {
                    ApprovalRisk.NEEDS_APPROVAL
                } else {
                    ApprovalRisk.ALLOWED
                }
            }
            // Terminal tool (PARITY_LIST §6a) — uska command yahi classify
            // hota hai (classifyCommand dekho).
            "terminal" -> {
                val command = with(ToolJson) { parseArgs(argsJson).string("command") }
                if (command == null) ApprovalRisk.ALLOWED else classifyCommand(command)
            }
            // execute_code (PARITY_LIST §6a) — script ka code bhi wahi
            // jaanch se guzarta hai (asal check_execute_code_guard jaisa).
            "execute_code" -> {
                val code = with(ToolJson) { parseArgs(argsJson).string("code") }
                if (code == null) ApprovalRisk.ALLOWED else classifyCommand(code)
            }
            else -> ApprovalRisk.ALLOWED
        }
    }

    /**
     * Aane wale terminal command ka darja (terminal tool ke liye).
     * Hardline: kabhi nahi. Dangerous: anumati se.
     */
    fun classifyCommand(command: String): ApprovalRisk {
        if (isHardlineCommand(command)) return ApprovalRisk.BLOCKED
        if (isDangerousCommand(command)) return ApprovalRisk.NEEDS_APPROVAL
        return ApprovalRisk.ALLOWED
    }

    /** Pehla matching dangerous pattern + uski description (asal `detect_dangerous_command`). */
    fun detectDangerous(command: String): DangerousFinding? {
        val c = command.trim().lowercase()
        for ((pattern, description) in DANGEROUS_PATTERNS) {
            if (pattern.containsMatchIn(c)) return DangerousFinding(description, description)
        }
        return null
    }

    /** Bypass on hai? Frozen yolo, session yolo, ya mode off (asal `is_approval_bypass_active_for_session`). */
    fun isBypassActive(sessionKey: String): Boolean {
        return yoloMode || sessionYolo.isBypassActive(sessionKey) || approvalMode == ApprovalMode.OFF
    }

    /** Is session ke liye yeh pattern pehle se approve hai (session ya always)? */
    fun isApproved(sessionKey: String, patternKey: String): Boolean {
        if (patternKey.isEmpty()) return false
        if (permanentApproved.contains(patternKey)) return true
        return sessionApproved[sessionKey]?.contains(patternKey) == true
    }

    /** Permanent allowlist ek baar load karo (pehli zaroorat par). */
    private suspend fun ensurePermanentLoaded() {
        if (permanentLoaded) return
        permanentLoaded = true
        try {
            val loaded = loadPermanentAllowlist?.invoke() ?: emptySet()
            permanentApproved.addAll(loaded)
        } catch (_: Exception) {
            // Fail-open: allowlist na mile toh khaali se chalo.
        }
    }

    /** Ek approval hua — denial tally saaf karo (asal `_reset_denials`). */
    private fun onApproved(sessionKey: String) {
        denialBreaker.resetDenials(sessionKey)
    }

    /**
     * Anumati maango — jawab aane tak ruko.
     *
     * Kram (asal `check_all_command_guards` + `_human_decision`):
     * 1. Bypass (yolo/mode off) → seedha haan.
     * 2. Session/always approve pattern → seedha haan.
     * 3. SMART mode + command ho toh pehle guardian LLM:
     *    APPROVE → haan; DENY → ginati badhao, phir human wait
     *    (sirf once/deny); ESCALATE → normal human wait.
     * 4. Human wait (gateway queue, coalescing ke saath): timeout,
     *    mana, interrupt ya withdraw par **na** — kabhi khud haan nahi.
     */
    suspend fun requestApproval(
        toolName: String,
        summary: String,
        argsJson: String,
        sessionId: String = "",
        command: String? = null,
        description: String? = null,
        patternKey: String = "",
        patternKeys: List<String> = emptyList(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        autoDeny: Boolean = false
    ): ApprovalOutcome {
        ensurePermanentLoaded()
        if (autoDeny) {
            return ApprovalOutcome(approved = false)
        }
        if (isBypassActive(sessionId)) {
            onApproved(sessionId)
            return ApprovalOutcome(approved = true)
        }
        if (patternKey.isNotEmpty() && isApproved(sessionId, patternKey)) {
            onApproved(sessionId)
            return ApprovalOutcome(approved = true)
        }
        var smartDenied = false
        val guardian = smartApproval
        if (approvalMode == ApprovalMode.SMART && command != null && guardian != null) {
            when (guardian.assess(sessionId, command, description ?: "")) {
                SmartVerdict.APPROVE -> {
                    onApproved(sessionId)
                    return ApprovalOutcome(approved = true, smartApproved = true)
                }
                SmartVerdict.DENY -> {
                    denialBreaker.recordDenial(sessionId)
                    smartDenied = true
                    // Human present (app ki UI/API surface hai) → owner
                    // override kar sakta hai (sirf once/deny).
                }
                SmartVerdict.ESCALATE -> {
                    // Normal human wait ki taraf.
                }
            }
        }
        // Human wait — coalescing: leader ka `once` mile toh fresh prompt.
        // Timeout asal `approvals.timeout` se aata hai (timeoutMs param);
        // kam se kam 1s, taaki 0/negative kabhi turant-timeout na bane.
        val waitTimeoutSeconds = maxOf(1L, timeoutMs / 1000)
        var attempt = 0
        while (true) {
            attempt++
            val requestId = UUID.randomUUID().toString().replace("-", "")
            val data = GatewayApprovalData(
                command = command ?: summary,
                description = description ?: summary,
                patternKey = patternKey,
                patternKeys = patternKeys.ifEmpty { listOf(patternKey).filter { it.isNotEmpty() } },
                sessionKey = sessionId,
                surface = "gateway",
                requestId = requestId
            )
            var request: ApprovalRequest? = null
            try {
                val decision = gatewayWait.awaitDecision(
                    sessionId, data, { _ ->
                        // Notify sirf leader path par chalta hai (enqueue
                        // hone par) — follower ka koi alag prompt nahi
                        // banta, isliye follower flow me kabhi nahi aata.
                        val r = ApprovalRequest(
                            id = requestId,
                            toolName = toolName,
                            summary = summary,
                            argsJson = argsJson,
                            sessionKey = sessionId,
                            command = command,
                            description = description,
                            patternKey = patternKey,
                            patternKeys = data.patternKeys,
                            smartDenied = smartDenied,
                            allowPersistChoices = !smartDenied
                        )
                        request = r
                        _pendingRequests.value = _pendingRequests.value + r
                    },
                    waitTimeoutSeconds
                )
                if (decision == null) {
                    // Leader ka `once` sirf leader ke liye tha — fresh prompt.
                    if (attempt >= 10) {
                        return ApprovalOutcome(approved = false)
                    }
                    continue
                }
                return outcomeFromDecision(decision, sessionId, data.patternKeys, smartDenied)
            } finally {
                request?.let { r ->
                    _pendingRequests.value =
                        _pendingRequests.value.filter { it.id != r.id }
                }
            }
        }
    }

    private fun outcomeFromDecision(
        decision: GatewayDecision,
        sessionId: String,
        patternKeys: List<String>,
        smartDenied: Boolean
    ): ApprovalOutcome {
        if (decision.notifyFailed) {
            return ApprovalOutcome(
                approved = false, notifyFailed = true,
                breakerAddendum = denialBreaker.addendum(sessionId)
            )
        }
        if (decision.cancelled != null) {
            return ApprovalOutcome(
                approved = false, cancelled = decision.cancelled,
                breakerAddendum = denialBreaker.addendum(sessionId)
            )
        }
        if (!decision.resolved) {
            return ApprovalOutcome(
                approved = false,
                breakerAddendum = denialBreaker.addendum(sessionId)
            )
        }
        return when (decision.choice) {
            GATEWAY_CHOICE_ONCE -> {
                onApproved(sessionId)
                ApprovalOutcome(approved = true, choice = decision.choice, reason = decision.reason)
            }
            GATEWAY_CHOICE_SESSION -> {
                if (patternKeys.isNotEmpty()) {
                    sessionApproved.getOrPut(sessionId) { ConcurrentHashMap.newKeySet() }
                        .addAll(patternKeys)
                }
                onApproved(sessionId)
                ApprovalOutcome(approved = true, choice = decision.choice, reason = decision.reason)
            }
            GATEWAY_CHOICE_ALWAYS -> {
                if (patternKeys.isNotEmpty()) {
                    permanentApproved.addAll(patternKeys)
                    try {
                        persistPermanentAllowlist?.invoke(permanentApproved.toSet())
                    } catch (_: Exception) {
                        // Best-effort persist.
                    }
                }
                onApproved(sessionId)
                ApprovalOutcome(approved = true, choice = decision.choice, reason = decision.reason)
            }
            else -> {
                // deny (ya koi aur choice) — human deny breaker ki
                // ginati NAHI badhata (sirf guardian-DENY badhata hai).
                ApprovalOutcome(
                    approved = false, choice = decision.choice,
                    reason = decision.reason, smartDenied = smartDenied,
                    breakerAddendum = denialBreaker.addendum(sessionId)
                )
            }
        }
    }

    /** Kisi pending request ka jawab do — true mila toh woh chalega (asal `/approve` FIFO). */
    fun decide(requestId: String, approved: Boolean): Boolean {
        return gatewayWait.resolveById(
            requestId,
            if (approved) GATEWAY_CHOICE_ONCE else GATEWAY_CHOICE_DENY
        )
    }

    /** Pending request ka jawab choice ke saath do (API: once/session/always/deny). */
    fun resolveChoice(requestId: String, choice: String, reason: String? = null): Boolean {
        val normalized = when (choice.lowercase()) {
            GATEWAY_CHOICE_ONCE, GATEWAY_CHOICE_SESSION,
            GATEWAY_CHOICE_ALWAYS, GATEWAY_CHOICE_DENY -> choice.lowercase()
            "approve" -> GATEWAY_CHOICE_ONCE
            else -> return false
        }
        return gatewayWait.resolveById(requestId, normalized, reason = reason)
    }

    /** Pending request wapas lo (withdrawal — user deny nahi). */
    fun withdrawRequest(requestId: String, cause: String): Boolean {
        return gatewayWait.withdrawById(requestId, cause)
    }

    /** Saare pending requests ko mana kar do (jaise app band hote hue). */
    fun denyAllPending() {
        val ids = _pendingRequests.value.map { it.id }
        for (id in ids) gatewayWait.resolveById(id, GATEWAY_CHOICE_DENY)
    }

    /** Ek session ke pending approvals (API ke liye). */
    fun listPending(sessionKey: String): List<Map<String, Any?>> {
        return gatewayWait.list(sessionKey)
    }

    /** Saare sessions me pending approvals ki ginati. */
    fun pendingCount(): Int = gatewayWait.pendingCount()

    // ------------------------------------------------------------------
    // Yolo — per-session (asal `approval_yolo.py`)
    // ------------------------------------------------------------------

    /** Session yolo toggle/set — persist write live flip se PEHLE hoti hai (asal jaisa). */
    fun toggleSessionYolo(
        sessionKey: String,
        enabled: Boolean? = null,
        persisted: Boolean = false
    ): Boolean {
        return sessionYolo.toggle(sessionKey, enabled, persisted) { newState ->
            yoloPersist?.invoke(sessionKey, newState)
        }
    }

    /** Persisted yolo ko naye process me dobara chalu karo. */
    fun restoreSessionYolo(sessionKey: String, persisted: Boolean): Boolean {
        return sessionYolo.restore(sessionKey, persisted)
    }

    /** Live bypass ko naye session id par le jao (compression rotation / branch). */
    fun transferSessionYolo(oldKey: String, newKey: String) {
        sessionYolo.transfer(oldKey, newKey)
    }

    /** Session ka approval/yolo state hatao. */
    fun clearSession(sessionKey: String) {
        sessionYolo.clear(sessionKey)
        sessionApproved.remove(sessionKey)
        gatewayWait.unregister(sessionKey)
    }

    // ------------------------------------------------------------------
    // Hardline — kabhi nahi (approval_detection.py ki hardline list)
    // ------------------------------------------------------------------

    /**
     * Hardline commands — koi recovery nahi (root wipe, raw device,
     * shutdown, fork bomb). Yolo ya koi mode inhe nahi chala sakta.
     */
    fun isHardlineCommand(command: String): Boolean {
        val c = command.trim().lowercase()
        return HARDLINE_PATTERNS.any { it.containsMatchIn(c) }
    }

    /**
     * Dangerous commands — wapas laya ja sakta hai par nuksan bada hai
     * (curl|sh, chmod -R 777, git reset --hard, sensitive jagah likhai).
     */
    fun isDangerousCommand(command: String): Boolean {
        return detectDangerous(command) != null
    }
}
