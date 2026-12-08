package com.hermes.agent.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * ApprovalGate — khatarnak kaam se pehle user ki anumati
 * (FINAL_PLAN Kadam 5).
 *
 * Asal roop: `tools/approval.py` (gate flow + per-session state) +
 * `tools/approval_detection.py` (hardline/dangerous pattern tables) +
 * `tools/approval_floors.py` (pre-gate blocks). Kotlin me yeh Android
 * ka asal dialog/notification hoga — yeh class sirf faisla + intezaar
 * ka dhancha hai; dialog dikhana UI ka kaam hai (Kadam 7 settings
 * screen se judega; tab tak koi observer na ho toh request timeout par
 * **mana** hoti hai — kabhi khud se haan nahi).
 *
 * Teen darje (asal ke wahi):
 * - `ALLOWED` — seedha chalega (padhna, wapas lene layak kaam).
 * - `NEEDS_APPROVAL` — user ke haan ke bina nahi chalega.
 * - `BLOCKED` — kabhi nahi chalega (hardline), chahe yolo on ho.
 *
 * Yolo mode asal me import-time par freeze hota hai (env se) taaki
 * process ke andar koi skill use badal kar gate se bach na sake
 * (approval.py ka comment) — yaha yeh sirf Kadam 7 ki settings se
 * badlega, aur hardline par tab bhi lagu nahi hoga.
 */
enum class ApprovalRisk {
    /** Seedha chalega. */
    ALLOWED,

    /** User ke haan ke bina nahi chalega. */
    NEEDS_APPROVAL,

    /** Kabhi nahi chalega — hardline (yolo se bhi nahi). */
    BLOCKED
}

data class ApprovalRequest(
    val id: String,
    val toolName: String,
    /** User ko dikhne wala ek-line bayan (kya hone wala hai). */
    val summary: String,
    val argsJson: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

class ApprovalGate {
    /**
     * Yolo mode — on ho toh NEEDS_APPROVAL bhi bina puche chalega.
     * Default band. Hardline BLOCKED par iska koi asar nahi.
     */
    @Volatile
    var yoloMode: Boolean = false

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

    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /** Lagatar mana hone par circuit breaker (asal denial breaker). */
    private var consecutiveDenials: Int = 0

    companion object {
        /** Koi jawab na aaye toh itni der baad khud mana (5 minute). */
        const val DEFAULT_TIMEOUT_MS: Long = 5 * 60 * 1000L

        /** Lagatar itni baar mana hone par aage ke requests khud mana. */
        const val DENIAL_BREAKER_LIMIT: Int = 3

        private val HARDLINE_PATTERNS = listOf(
            Regex("""(^|[;&|]\s*)(sudo\s+)?rm\s+(-[a-z]*r[a-z]*f|--recursive\s+--force)\s+/(?:\s|$|;)"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?rm\s+--no-preserve-root"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?(mkfs|dd)\b[^|]*\s+of=/dev/"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?(shutdown|reboot|poweroff|halt)\b"""),
            Regex("""\:\(\)\s*\{\s*\:\s*\|\s*\:\s*&\s*\}\s*;"""),
            Regex("""(^|[;&|]\s*)>\s*/dev/(sd|nvme|hd)[a-z0-9]*\b""")
        )

        private val DANGEROUS_PATTERNS = listOf(
            Regex("""\b(curl|wget)\b[^|]*\|\s*(sh|bash)\b"""),
            Regex("""\bchmod\s+(-r\s+)?777\b"""),
            Regex("""\bgit\s+reset\s+--hard\b"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?(rm|mv|cp)\b[^;&|]*(~|[$]home)/\.ssh"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?(tee|sed\s+-i|cp|mv)\b[^;&|]*\.env\b"""),
            Regex(""">\s*/etc/"""),
            Regex("""(^|[;&|]\s*)(sudo\s+)?chmod\s+(-r\s+)?(777|a\+rwx)\s+/""")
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

    /**
     * Anumati maango — jawab aane tak ruko. Haan mile toh true.
     * Timeout, mana, ya breaker par false. **Kabhi khud haan nahi.**
     */
    suspend fun requestApproval(
        toolName: String,
        summary: String,
        argsJson: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): Boolean {
        if (yoloMode) return true
        if (consecutiveDenials >= DENIAL_BREAKER_LIMIT) return false
        val request = ApprovalRequest(
            id = UUID.randomUUID().toString(),
            toolName = toolName,
            summary = summary,
            argsJson = argsJson
        )
        val deferred = CompletableDeferred<Boolean>()
        waiting[request.id] = deferred
        _pendingRequests.value = _pendingRequests.value + request
        try {
            val approved = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
            if (approved) consecutiveDenials = 0 else consecutiveDenials++
            return approved
        } finally {
            waiting.remove(request.id)
            _pendingRequests.value = _pendingRequests.value.filter { it.id != request.id }
        }
    }

    /** Kisi pending request ka jawab do — true mila toh woh chalega. */
    fun decide(requestId: String, approved: Boolean): Boolean {
        val deferred = waiting[requestId] ?: return false
        deferred.complete(approved)
        return true
    }

    /** Saare pending requests ko mana kar do (jaise app band hote hue). */
    fun denyAllPending() {
        for ((_, deferred) in waiting) deferred.complete(false)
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
        val c = command.trim().lowercase()
        return DANGEROUS_PATTERNS.any { it.containsMatchIn(c) }
    }

}
