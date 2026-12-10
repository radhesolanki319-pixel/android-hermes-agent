package com.hermes.agent.agent.transports

import com.hermes.agent.memory.EgressRedaction
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Asal HERMES_TOOLS_MCP_SERVER_NAME — Hermes ke apne MCP tools server ka naam. */
const val HERMES_TOOLS_MCP_SERVER_NAME = "hermes-tools"

/** Ek user-assistant-tool turn ka natija (asal TurnResult; HermesAgent ke TurnResult se alag naam). */
data class CodexTurnResult(
    var finalText: String = "",
    val projectedMessages: MutableList<JsonObject> = mutableListOf(),
    var toolIterations: Int = 0,
    var interrupted: Boolean = false,
    /** Gair-bahali turn galti; null = koi galti nahi. */
    var error: String? = null,
    var turnId: String? = null,
    var threadId: String? = null,
    /** turn/start par bheja gaya asal text — input echo ko naye user event se alag pehchanne ke liye. */
    var submittedUserText: String? = null,
    var tokenUsageLast: JsonObject? = null,
    var modelContextWindow: Int? = null,
    var compacted: Boolean = false,
    /** Codex atak gaya lagta hai (turn timeout, band connection, token refresh fail): bulane wala agle turn par respawn kare. */
    var shouldRetire: Boolean = false,
)

/** Interactive approval ka darwaza: (command, description, allowPermanent) par Hermes ka choice ("once"/"session"/"always"/baaki = decline). */
interface CodexApprovalGate {
    suspend fun decide(command: String, description: String, allowPermanent: Boolean): String
}

/** Jab koi interactive approval gate na ho (cron, tests) toh default neetiyan. */
data class CodexServerRequestRouting(
    val autoApproveExec: Boolean = false,
    val autoApproveApplyPatch: Boolean = false,
)

/** thread/resume ne rakha hua thread wapas nahi diya; bulane wala neeti tay kare (asal CodexThreadResumeError). */
class CodexThreadResumeError(val threadId: String, detail: String) :
    CodexAppServerException(-32600, "codex thread ${threadId.take(8)} could not be resumed: $detail")

// Hermes ke tools.terminal.security_mode se Codex ke permissions profile id tak.
// Config gayab ho toh workspace-write (Codex ka apna default).
private val HERMES_TO_CODEX_PERMISSION_PROFILE = mapOf(
    "auto" to "workspace-write",
    "approval-required" to "read-only-with-approval",
    "unrestricted" to "full-access",
    "yolo" to "full-access",
)

private const val STDERR_TAIL_LINES = 12

// Kuch codex versions interrupt/upstream galti par turn/completed bheje bina
// agentMessage text me hi yeh nishan bhej dete hain.
private val TURN_ABORTED_MARKERS = listOf("<turn_aborted>", "<turn_aborted/>")

private val TEXT_PART_TYPES = setOf("text", "input_text")
private val IMAGE_PART_TYPES = setOf("image", "image_url", "input_image")
private val IMAGE_URL_SCHEMES = listOf("data:", "http://", "https://")

// Pakke credential-failure sanket: primary JSON-RPC error me bhi, ambient
// diagnostics me bhi — dono par bharosa.
private val OAUTH_REFRESH_FAILURE_HINTS = listOf(
    "invalid_grant", "invalid grant", "refresh token", "refresh_token", "token refresh", "token_refresh",
    "token has expired", "expired_token", "token_expired", "expired token", "not authenticated", "unauthenticated",
    "re-authenticate", "reauthenticate", "please log in", "please login", "no auth profile",
)

// Aam auth shabd sirf primary error me pakke hain: codex alag ChatGPT plugin
// prewarm failures ("HTTP 401 Unauthorized") diagnostics me likhta hai, waha
// ve kisi aur RPC galti ya timeout ko nahi dabane chahiye.
private val PRIMARY_ONLY_OAUTH_HINTS = listOf("401 unauthorized", "unauthorized", "oauth", "auth profile")

// Asal sandesh me ek jod: login host par hota hai, phone par nahi.
private const val OAUTH_REAUTH_HINT =
    "Codex authentication failed — your ChatGPT/Codex login looks expired or invalid. " +
        "Run `codex login` on the app-server host to refresh, then retry. " +
        "(Fall back to default runtime with `/codex-runtime auto` if the issue persists.)"

/** Primary error ya diagnostics OAuth tootna sabit kare toh re-auth ka ishara, warna null. */
internal fun classifyOAuthFailure(primary: String = "", diagnostics: String = ""): String? {
    val primaryLower = primary.lowercase()
    val diagnosticsLower = diagnostics.lowercase()
    if (OAUTH_REFRESH_FAILURE_HINTS.any { it in primaryLower } ||
        PRIMARY_ONLY_OAUTH_HINTS.any { it in primaryLower }
    ) {
        return OAUTH_REAUTH_HINT
    }
    return if (OAUTH_REFRESH_FAILURE_HINTS.any { it in diagnosticsLower }) OAUTH_REAUTH_HINT else null
}

/** Hermes approval choice se codex ka approval decision (app-server-protocol v2). "deny"/"timeout" dono decline — codex ke paas "prompt expired" wala taar-mulya nahi hai. */
internal fun approvalChoiceToCodexDecision(choice: String): String =
    when (choice) {
        "once" -> "accept"
        "session", "always" -> "acceptForSession"
        else -> "decline"
    }

/** Text me raw turn_aborted nishan ho toh sach (turn/completed bina terminal). */
internal fun hasTurnAbortedMarker(text: String?): Boolean =
    !text.isNullOrEmpty() && TURN_ABORTED_MARKERS.any { it in text }

/**
 * `thread/start` ki `input` list aur woh text jo taar wapas goonjega.
 * Text parts text rehte hain; image parts asal roop me chadte hain.
 */
internal fun buildTurnInput(userInput: JsonElement?): Pair<JsonArray, String> {
    if (userInput is JsonPrimitive && userInput.isString) {
        val text = userInput.content
        return buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) } to text
    }
    if (userInput !is JsonArray) {
        val text = when {
            userInput == null || userInput is JsonNull -> ""
            userInput is JsonPrimitive -> userInput.contentOrNull ?: userInput.toString()
            else -> userInput.toString()
        }
        return buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) } to text
    }
    val texts = mutableListOf<String>()
    val images = mutableListOf<JsonObject>()
    for (item in userInput) {
        if (item !is JsonObject) {
            if (item is JsonPrimitive && item.isString) {
                if (item.content.isNotBlank()) texts.add(item.content)
            } else if (item !is JsonNull) {
                texts.add(pyStr(item))
            }
            continue
        }
        val type = item.stringField("type")
        when {
            type in TEXT_PART_TYPES ->
                texts.add(item.stringField("text") ?: item.stringField("content") ?: "")
            type in IMAGE_PART_TYPES ->
                imagePartToTurnInput(item)?.let { images.add(it) }
        }
    }
    var text = texts.filter { it.isNotEmpty() }.joinToString("\n\n").trim()
    if (text.isEmpty() && images.isNotEmpty()) text = "What do you see in this image?"
    val items = buildJsonArray {
        if (text.isNotEmpty() || images.isEmpty()) {
            add(buildJsonObject { put("type", "text"); put("text", text) })
        }
        for (image in images) add(image)
    }
    return items to text
}

/** Ek Hermes image part ko app-server ke UserInput aakar me badlo (data:/http URL ya local path). */
private fun imagePartToTurnInput(item: JsonObject): JsonObject? {
    // Asal `item.get("image_url") or item.get("url") or ...` — khaali mulya bhi aage girta hai.
    var ref: JsonElement? = null
    for (key in listOf("image_url", "url", "path", "image")) {
        val candidate = item[key]
        if (candidate != null && candidate !is JsonNull &&
            !(candidate is JsonPrimitive && candidate.contentOrNull.isNullOrEmpty())
        ) {
            ref = candidate
            break
        }
    }
    if (ref is JsonObject) ref = ref["url"] ?: ref["path"]
    val refText = (ref as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (refText.isEmpty()) return null
    if (IMAGE_URL_SCHEMES.any { refText.startsWith(it) }) {
        return buildJsonObject { put("type", "image"); put("url", refText) }
    }
    return buildJsonObject {
        put("type", "localImage")
        put("path", refText.removePrefix("file://"))
    }
}

/** Ek fileChange item ke changes ka ek-line saar: "<n> add, <m> update: a.py, b.py, +k more". */
internal fun summarizeFileChanges(rawChanges: JsonArray?): String {
    if (rawChanges == null || rawChanges.isEmpty()) return "1 change pending"
    val changes = rawChanges.filterIsInstance<JsonObject>()
    val kinds = sortedMapOf<String, Int>()
    val paths = mutableListOf<String>()
    for (change in changes) {
        val kind = (change["kind"] as? JsonObject)?.stringField("type") ?: "update"
        kinds[kind] = (kinds[kind] ?: 0) + 1
        change.stringField("path")?.let { paths.add(it) }
    }
    val counts = kinds.entries.joinToString(", ") { "${it.value} ${it.key}" }
    var preview = paths.take(3).joinToString(", ")
    if (paths.size > 3) preview += ", +${paths.size - 3} more"
    return if (preview.isNotEmpty()) "$counts: $preview" else counts
}

/** Responses error payload ko "<code>: <message>" roop me (asal _format_responses_error). */
internal fun formatResponsesError(error: JsonElement?, responseStatus: String): String {
    fun field(name: String): String {
        val value = (error as? JsonObject)?.get(name) ?: return ""
        return if (value is JsonPrimitive) (value.contentOrNull ?: "").trim() else ""
    }
    val code = field("code")
    val message = field("message")
    if (code.isNotEmpty() && message.isNotEmpty()) return "$code: $message"
    if (message.isNotEmpty()) return message
    if (code.isNotEmpty()) return code
    if (error != null && error !is JsonNull) return pyStr(error)
    return "Responses API returned status '$responseStatus'"
}

private fun JsonElement?.asIdString(): String? {
    if (this == null || this is JsonNull) return null
    return (this as? JsonPrimitive)?.contentOrNull
}

/** `src.get(a) or src.get(b)` kram se — pehla gair-null scope id. */
private fun firstScopeId(vararg lookups: Triple<JsonObject?, String, String>): String? {
    for ((src, primary, fallback) in lookups) {
        if (src == null) continue
        // Asal `src.get(a) or src.get(b)`: khaali string bhi aage girta hai.
        val a = src[primary].asIdString()
        val observed = if (!a.isNullOrEmpty()) a else src[fallback].asIdString()
        if (observed != null) return observed
    }
    return null
}

/** Notification ka (threadId, turnId) — upar se, phir turn/item ke andar se. */
private fun notificationScopeIds(note: JsonObject): Pair<String?, String?> {
    val params = note["params"] as? JsonObject ?: return null to null
    val turn = params["turn"] as? JsonObject
    val item = params["item"] as? JsonObject
    return firstScopeId(
        Triple(params, "threadId", "thread_id"),
        Triple(turn, "threadId", "thread_id"),
        Triple(item, "threadId", "thread_id"),
    ) to firstScopeId(
        Triple(params, "turnId", "turn_id"),
        Triple(turn, "id", "turnId"),
        Triple(item, "turnId", "turn_id"),
    )
}

/**
 * Multiplexed notification is turn ka hai ya nahi. Ek connection par parent
 * aur hosted subagent threads dono chal sakte hain; spasht roop se videshi
 * thread/turn event is transcript ko nahi badalna chahiye. Bina scope wale
 * notifications protocol-sangat ke liye swikar hain.
 */
internal fun notificationBelongsToTurn(note: JsonObject, threadId: String?, turnId: String?): Boolean {
    val (seenThread, seenTurn) = notificationScopeIds(note)
    for ((expected, seen) in listOf(threadId to seenThread, turnId to seenTurn)) {
        if (expected != null && seen != null && seen != expected) return false
    }
    return true
}

/** thread/start ya thread/resume ke natije se thread id — alag codex versions use thread.id / sessionId / threadId me rakhte hain. */
internal fun extractThreadId(result: JsonObject): String? {
    val threadObj = result["thread"] as? JsonObject
    return threadObj?.get("id").asIdString()
        ?: threadObj?.get("sessionId").asIdString()
        ?: result["sessionId"].asIdString()
        ?: result["threadId"].asIdString()
}

/**
 * Codex app-server session adapter — asal
 * agent/transports/codex_app_server_session.py ka wafadar Android port.
 *
 * Har Hermes session ke liye ek Codex thread: `turn/start` chalata hai,
 * CodexEventProjector se streaming notifications khata hai, server-initiated
 * approval requests ko Hermes ke approval darwaze se jodta hai, radd ko
 * `turn/interrupt` me badalta hai, aur CodexTurnResult wapas deta hai jise
 * bulane wala apne messages me jodta hai. Asal subprocess ki jagah yaha
 * CodexAppServerClient (network transport) hai; baaki saara vyavhaar wahi.
 *
 * Thread-safe NAHI: ek samay ek hi bulane wala (asal ki tarah).
 */
class CodexAppServerSession(
    private val cwd: String,
    permissionProfile: String? = null,
    private val approvalGate: CodexApprovalGate? = null,
    private val onEvent: ((JsonObject) -> Unit)? = null,
    private val requestRouting: CodexServerRequestRouting = CodexServerRequestRouting(),
    private val clientFactory: () -> CodexAppServerClient,
    private val model: String? = null,
    private val modelProvider: String? = null,
    private val developerInstructions: String? = null,
    resumeThreadId: String? = null,
    private val historySeed: String? = null,
    terminalSecurityMode: String = "auto",
    private val hermesVersion: String = "0.1",
    private val debugLog: (String) -> Unit = { },
) {
    // Thread/start par permissions NAHI bheje jate (asal ki tarah): codex use
    // experimentalApi ke peeche rakhta hai. Yeh profile sirf pehchan ke liye hai.
    val permissionProfile: String = permissionProfile
        ?: HERMES_TO_CODEX_PERMISSION_PROFILE[terminalSecurityMode]
        ?: "workspace-write"

    private val sessionModel: String? = model?.trim()?.ifEmpty { null }
    private val sessionModelProvider: String? = modelProvider?.trim()?.ifEmpty { null }
    private var resumeThreadId: String? = resumeThreadId

    // Is thread ko aakhri baar mila service tier; null = codex ka apna default,
    // kabhi override nahi. Resume ke baad tier agyaat hota hai (TIER_UNKNOWN).
    private var serviceTierSent: Any? = null

    private var client: CodexAppServerClient? = null

    /** Abhi ka codex thread id; shuru na hua ho toh null. */
    var threadId: String? = null
        private set

    @Volatile private var interruptRequested: Boolean = false

    @Volatile private var activeTurnId: String? = null

    // Chal rahe fileChange items (item/started se item/completed tak):
    // approval params me changeset nahi hota, isliye prompt ka saar yahi se banta hai.
    private val pendingFileChanges = mutableMapOf<String, String>()

    @Volatile private var closed: Boolean = false

    /**
     * Connection, handshake, aur `thread/start` (ya rakhe hue id ke liye
     * `thread/resume`); dobara bulana surakshit, thread id wapas. Fail resume
     * ek baar CodexThreadResumeError deta hai; agli call usi handshaken
     * client par naya thread shuru karti hai.
     */
    suspend fun ensureStarted(): String {
        threadId?.let { return it }
        if (client == null) {
            val created = clientFactory()
            client = created
            created.initialize(
                clientName = "hermes",
                clientTitle = "Hermes Agent",
                clientVersion = hermesVersion,
            )
        }
        val activeClient = client!!
        // Hermes ka bana system prompt (SOUL.md, memory, channel overrides)
        // thread par EK baar developerInstructions ke roop me jata hai:
        // codex apni base instructions rakhta hai aur ise har model request
        // ka pehla developer message banata hai.
        val params = mutableMapOf<String, JsonElement>()
        params["cwd"] = JsonPrimitive(cwd)
        params["personality"] = JsonPrimitive("none")
        if (!developerInstructions.isNullOrBlank()) {
            params["developerInstructions"] = JsonPrimitive(developerInstructions)
        }
        sessionModelProvider?.let { params["modelProvider"] = JsonPrimitive(it) }
        sessionModel?.let { params["model"] = JsonPrimitive(it) }
        val paramsObj = JsonObject(params)

        val wanted = resumeThreadId
        val startedId: String
        if (wanted != null) {
            resumeThreadId = null // rakhe hue id par ek hi koshish
            startedId = resumeThread(activeClient, wanted, paramsObj)
            serviceTierSent = TIER_UNKNOWN
            debugLog("codex app-server thread resumed: id=${startedId.take(8)} cwd=$cwd")
        } else {
            val freshParams = if (historySeed != null) {
                // Hermes ka purana transcript sirf naye thread par developer
                // instructions ke saath jata hai; resumed thread ke paas
                // baatchit pehle se hoti hai.
                val merged = listOfNotNull(
                    (paramsObj["developerInstructions"] as? JsonPrimitive)?.contentOrNull,
                    historySeed,
                ).filter { it.isNotEmpty() }.joinToString("\n\n")
                JsonObject(params + ("developerInstructions" to JsonPrimitive(merged)))
            } else {
                paramsObj
            }
            val result = activeClient.request("thread/start", freshParams, timeoutSeconds = 15.0)
            startedId = extractThreadId(result)
                ?: throw CodexAppServerException(
                    -32603,
                    "codex thread/start returned no thread id (payload keys: ${result.keys.sorted()})",
                )
            serviceTierSent = null // naya thread codex ke apne configured tier par chalta hai
            debugLog("codex app-server thread started: id=${startedId.take(8)} profile=$permissionProfile cwd=$cwd")
        }
        threadId = startedId
        return startedId
    }

    private suspend fun resumeThread(
        activeClient: CodexAppServerClient,
        wanted: String,
        params: JsonObject,
    ): String {
        val merged = buildJsonObject {
            put("threadId", wanted)
            for ((k, v) in params) put(k, v)
        }
        val result = try {
            activeClient.request("thread/resume", merged, timeoutSeconds = 15.0)
        } catch (e: CodexAppServerException) {
            throw CodexThreadResumeError(wanted, e.message)
        }
        val resumedId = extractThreadId(result)
        if (resumedId != wanted) {
            throw CodexThreadResumeError(wanted, "app-server answered with thread '${resumedId?.take(8)}'")
        }
        return wanted
    }

    /** Session band karo; dobara bulana surakshit. */
    fun close() {
        if (closed) return
        closed = true
        activeTurnId = null
        client?.let { c ->
            try { c.close() } catch (_: Exception) { }
        }
        client = null
        threadId = null
    }

    /** Idempotent: active turn loop ko turn/interrupt bhej kar unwind karne ka sanket. */
    fun requestInterrupt() {
        interruptRequested = true
    }

    /** Chal rahe Codex turn me user ka margdarshan `turn/steer` se jodo. Safal ho toh true. */
    suspend fun requestSteer(text: String): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        val turnId = activeTurnId
        val tid = threadId
        val activeClient = client
        if (turnId == null || tid == null || activeClient == null) return false
        val response = try {
            activeClient.request(
                "turn/steer",
                buildJsonObject {
                    put("threadId", tid)
                    put(
                        "input",
                        buildJsonArray {
                            add(buildJsonObject { put("type", "text"); put("text", cleaned) })
                        },
                    )
                    put("expectedTurnId", turnId)
                },
                timeoutSeconds = 10.0,
            )
        } catch (e: CodexAppServerException) {
            debugLog("turn/steer rejected for active Codex turn: ${e.message}")
            return false
        } catch (e: CodexAppServerTimeoutException) {
            debugLog("turn/steer rejected for active Codex turn: timeout")
            return false
        }
        val acceptedTurnId = response["turnId"].asIdString()
        return acceptedTurnId == null || acceptedTurnId == turnId
    }

    /** Ek detail (exception ya string) ka asal str() jaisa roop. */
    private fun displayOf(detail: Any?): String = when (detail) {
        null -> ""
        is CodexAppServerTransportException -> detail.message
        is CodexAppServerException -> "codex app-server error ${detail.code}: ${detail.message}"
        is Throwable -> detail.message ?: detail.toString()
        else -> detail.toString()
    }

    /** User ke liye galti string + majboori-se-redact kiya diagnostics tail (raaz chat output me na jaye). */
    private fun formatErrorWithDiagnostics(prefix: String, exc: Any?, tailLines: Int = STDERR_TAIL_LINES): String {
        val excStr = displayOf(exc)
        val base = if (excStr.isNotEmpty()) "$prefix: $excStr" else prefix
        val tail = try {
            client?.stderrTail(tailLines) ?: emptyList()
        } catch (e: Exception) {
            return base
        }
        val joined = tail.map { it.trimEnd() }.filter { it.isNotEmpty() }.joinToString("\n")
        if (joined.isBlank()) return base
        return "$base\ncodex stderr (last ${tail.size} lines):\n${EgressRedaction.redactSensitiveText(joined, force = true)}"
    }

    private fun diagnosticsBlob(n: Int): String {
        val activeClient = client ?: return ""
        return activeClient.stderrTail(n).joinToString("\n")
    }

    private fun retire(result: CodexTurnResult, error: String) {
        result.error = error
        result.shouldRetire = true
    }

    private fun setClassifiedError(result: CodexTurnResult, prefix: String, classifyText: String, detail: Any?) {
        // OAuth fail -> re-auth ishara AUR retire (token store toota hai,
        // JSON-RPC thik hone ke bawajood); warna diagnostics tail.
        val hint = classifyOAuthFailure(classifyText, diagnostics = diagnosticsBlob(40))
        if (hint != null) {
            retire(result, hint)
        } else {
            result.error = formatErrorWithDiagnostics(prefix, detail)
        }
    }

    private suspend fun startFor(result: CodexTurnResult): Boolean {
        try {
            ensureStarted()
        } catch (e: CodexAppServerException) {
            retire(result, formatErrorWithDiagnostics("codex app-server startup failed", e))
            return false
        } catch (e: CodexAppServerTimeoutException) {
            retire(result, formatErrorWithDiagnostics("codex app-server startup failed", e))
            return false
        }
        result.threadId = threadId
        return true
    }

    private suspend fun requestFor(
        result: CodexTurnResult,
        method: String,
        params: JsonObject,
        label: String,
    ): JsonObject? {
        val activeClient = client ?: return null
        return try {
            activeClient.request(method, params, timeoutSeconds = 10.0)
        } catch (e: CodexAppServerTransportException) {
            retire(result, formatErrorWithDiagnostics("$label failed", e))
            null
        } catch (e: CodexAppServerException) {
            setClassifiedError(result, "$label failed", e.message, e)
            null
        } catch (e: CodexAppServerTimeoutException) {
            val hint = classifyOAuthFailure(diagnostics = diagnosticsBlob(40))
            retire(result, hint ?: formatErrorWithDiagnostics("$label timed out", e))
            null
        }
    }

    /**
     * Codex beech turn me band ho gaya ho toh deadline ka intezaar kiye bina
     * bahar aao. Snapshot wala client hi faisla karta hai: close() doosri
     * thread se client ko null kar de toh turn khatm hona chahiye.
     */
    private fun connectionDied(result: CodexTurnResult, snapshot: CodexAppServerClient?): Boolean {
        if (snapshot == null || closed || client !== snapshot) {
            result.interrupted = true
            retire(result, "codex app-server session closed while the turn was in flight")
            return true
        }
        if (snapshot.isAlive()) return false
        val hint = classifyOAuthFailure(diagnostics = diagnosticsBlob(60))
        retire(
            result,
            hint ?: formatErrorWithDiagnostics(
                "codex app-server connection closed unexpectedly",
                null,
                tailLines = 20,
            ),
        )
        return true
    }

    /**
     * Ek in-scope notification ko display, accounting, file-change tracking
     * aur projector — chaaro taraf bhejo. (projection, aborted) wapas;
     * aborted = agent text me terminal turn_aborted nishan tha.
     */
    private fun absorbNotification(
        result: CodexTurnResult,
        projector: CodexEventProjector,
        note: JsonObject,
    ): Pair<ProjectionResult, Boolean> {
        onEvent?.let { callback ->
            try { callback(note) } catch (e: Exception) {
                debugLog("on_event callback raised: ${e.message}")
            }
        }
        applyAccountingNotification(result, note)
        trackPendingFileChange(note)
        val projection = projector.project(note)
        if (projection.messages.isNotEmpty()) result.projectedMessages.addAll(projection.messages)
        if (projection.isToolIteration) result.toolIterations += 1
        var aborted = false
        if (projection.finalText != null) {
            // Ek turn me kai agentMessage items: aakhri hi pakka hai.
            result.finalText = projection.finalText
            aborted = hasTurnAbortedMarker(projection.finalText)
            if (aborted) {
                result.interrupted = true
                if (result.error == null) result.error = "codex reported turn_aborted"
            }
        }
        return projection to aborted
    }

    /**
     * Ek user message bhejo aur turn/completed tak ruko, approvals ko jodte
     * hue aur items ko project karte hue.
     *
     * model / reasoningEffort `turn/start` par jate hain (codex inhe is aur
     * aage ke turns par lagata hai). serviceTier sirf tab jata hai jab is
     * thread ko mile hue tier se alag ho; chayan ke baad null use saaf karta hai.
     *
     * postToolQuietTimeoutSeconds: codex tool completion ke baad itni der
     * chup rahe toh sirf chetaavni (debug log) — taar ki chuppi atakne ka
     * saboot nahi; sirf connection band hona ya turnTimeout hi retire karta hai.
     */
    suspend fun runTurn(
        userInput: JsonElement?,
        model: String? = null,
        reasoningEffort: String? = null,
        serviceTier: String? = null,
        turnTimeoutSeconds: Double = 600.0,
        notificationPollTimeoutSeconds: Double = 0.25,
        postToolQuietTimeoutSeconds: Double = 90.0,
    ): CodexTurnResult {
        val result = CodexTurnResult()
        if (startFor(result)) {
            // Pehle saaf mat karo: ensureStarted ke dauraan aaya hard stop
            // Codex turn shuru hone se pehle maana jana chahiye.
            if (interruptRequested) {
                result.interrupted = true
            } else {
                val (inputItems, submittedText) = buildTurnInput(userInput)
                result.submittedUserText = submittedText
                val params = buildJsonObject {
                    put("threadId", threadId ?: "")
                    put("input", inputItems)
                    if (!model.isNullOrEmpty()) put("model", model)
                    if (reasoningEffort != null) put("effort", reasoningEffort)
                    if (serviceTierSent === TIER_UNKNOWN || serviceTier != serviceTierSent) {
                        if (serviceTier == null) put("serviceTier", JsonNull) else put("serviceTier", serviceTier)
                    }
                }
                val ts = requestFor(result, "turn/start", params, "turn/start")
                if (ts != null) {
                    serviceTierSent = serviceTier
                    runStartedTurn(result, ts, turnTimeoutSeconds, notificationPollTimeoutSeconds, postToolQuietTimeoutSeconds)
                }
            }
        }
        interruptRequested = false
        return result
    }

    private suspend fun runStartedTurn(
        result: CodexTurnResult,
        ts: JsonObject,
        turnTimeoutSeconds: Double,
        notificationPollTimeoutSeconds: Double,
        postToolQuietTimeoutSeconds: Double,
    ) {
        val projector = CodexEventProjector()
        val snapshot = client
        result.turnId = (ts["turn"] as? JsonObject)?.get("id").asIdString()
        activeTurnId = result.turnId
        // Tool ke baad ki chuppi ka timer: har tool completion par chalu,
        // doosri harkat par saaf. Sirf nigrani — kabhi interrupt/retire nahi.
        var lastToolCompletionAtNanos: Long? = null

        fun warnIfQuiet(): Boolean {
            val last = lastToolCompletionAtNanos ?: return false
            if ((System.nanoTime() - last) / 1e9 <= postToolQuietTimeoutSeconds) return false
            lastToolCompletionAtNanos = null
            debugLog(
                "codex has emitted no events for ${postToolQuietTimeoutSeconds.toLong()}s after a tool result; " +
                    "still waiting (turn deadline ${turnTimeoutSeconds.toLong()}s)",
            )
            return false
        }

        suspend fun onServerRequest(sreq: JsonObject): Boolean {
            // Pending notifications pehle nikalo (seemit) taaki approval ke
            // faisle ke liye pendingFileChanges taaza ho aur display events
            // onEvent tak pahunche.
            var turnComplete = false
            if (snapshot != null) {
                for (i in 0 until 8) {
                    val pending = snapshot.takeNotification(0.0) ?: break
                    if (!notificationBelongsToTurn(pending, threadId, result.turnId)) {
                        debugLog("ignoring foreign codex notification while draining server request: method=${pending.stringField("method")}")
                        continue
                    }
                    val (proj, aborted) = absorbNotification(result, projector, pending)
                    if (proj.isToolIteration) lastToolCompletionAtNanos = System.nanoTime()
                    turnComplete = turnComplete || aborted
                }
            }
            handleServerRequest(sreq)
            // Approval ka aana-jaana zinda sanket hai — chuppi ki chetaavni na lage.
            lastToolCompletionAtNanos = null
            return turnComplete
        }

        fun onNote(note: JsonObject, method: String): Boolean {
            val (projection, aborted) = absorbNotification(result, projector, note)
            if (projection.isToolIteration) {
                lastToolCompletionAtNanos = System.nanoTime()
            } else if (projection.messages.isNotEmpty() || projection.finalText != null) {
                lastToolCompletionAtNanos = null
            }
            if (method != "turn/completed") return aborted
            val turnObj = (note["params"] as? JsonObject)?.get("turn") as? JsonObject
            val turnStatus = turnObj?.stringField("status")
            val turnError = turnObj?.get("error")
            if (turnStatus != null && turnStatus !in setOf("completed", "interrupted") && turnError != null) {
                val errMsg = formatResponsesError(turnError, turnStatus)
                setClassifiedError(result, "turn ended status=$turnStatus", errMsg, errMsg)
            }
            return true
        }

        driveTurn(
            result,
            clientSnapshot = snapshot,
            turnTimeoutSeconds = turnTimeoutSeconds,
            notificationPollTimeoutSeconds = notificationPollTimeoutSeconds,
            timeoutLabel = "turn",
            beforePoll = ::warnIfQuiet,
            onServerRequest = ::onServerRequest,
            onNote = ::onNote,
            acceptFinalTextAtDeadline = true,
        )
        activeTurnId = null
    }

    /**
     * Current thread ke liye Codex-native history compaction chalao.
     * `thread/compact/start` turant wapas aata hai (koi turn id nahi);
     * pragati aam turn/item notifications se aati hai, isliye milte hue
     * turn/completed ka intezaar hota hai.
     */
    suspend fun compactThread(
        turnTimeoutSeconds: Double = 600.0,
        notificationPollTimeoutSeconds: Double = 0.25,
    ): CodexTurnResult {
        val result = CodexTurnResult()
        if (!startFor(result)) return result
        interruptRequested = false
        val projector = CodexEventProjector()
        val tid = threadId ?: return result
        if (requestFor(result, "thread/compact/start", buildJsonObject { put("threadId", tid) }, "thread/compact/start") == null) {
            return result
        }

        fun preScopeFilter(note: JsonObject, method: String): Boolean {
            if (result.turnId != null) return true
            val (observedThreadId, observedTurnId) = notificationScopeIds(note)
            if (method == "turn/started") {
                if (observedThreadId != null && observedThreadId != tid) {
                    debugLog("ignoring foreign compact turn/started: thread=$observedThreadId")
                    return false
                }
                if (observedTurnId == null) {
                    debugLog("ignoring compact turn/started without a turn id")
                    return false
                }
                result.turnId = observedTurnId
            } else if (observedTurnId != null || method in setOf("item/completed", "turn/completed")) {
                // Naye turn/started se pehle terminal/projectable events purane ya agyaat hain.
                debugLog("ignoring codex notification before compact turn start: method=$method")
                return false
            }
            return true
        }

        fun onNote(note: JsonObject, method: String): Boolean {
            val (_, aborted) = absorbNotification(result, projector, note)
            if (method !in setOf("turn/started", "turn/completed")) return aborted
            val turnObj = (note["params"] as? JsonObject)?.get("turn") as? JsonObject
            result.turnId = turnObj?.get("id").asIdString() ?: result.turnId
            if (method == "turn/started") return aborted
            val turnStatus = turnObj?.stringField("status")
            if (turnStatus == "interrupted") {
                result.interrupted = true
                if (result.error == null) result.error = "compact turn interrupted"
            } else if (turnStatus != null && turnStatus != "completed") {
                val errMsg = formatResponsesError(turnObj?.get("error"), turnStatus)
                setClassifiedError(result, "compact turn ended status=$turnStatus", errMsg, errMsg)
            }
            return true
        }

        suspend fun onServerRequest(sreq: JsonObject): Boolean {
            handleServerRequest(sreq)
            return false
        }

        driveTurn(
            result,
            clientSnapshot = client,
            turnTimeoutSeconds = turnTimeoutSeconds,
            notificationPollTimeoutSeconds = notificationPollTimeoutSeconds,
            timeoutLabel = "compact turn",
            onServerRequest = ::onServerRequest,
            onNote = ::onNote,
            preScopeFilter = ::preScopeFilter,
        )
        return result
    }

    /**
     * runTurn / compactThread ka saajha poll loop — turn/completed ya
     * deadline tak. Har chakkar: interrupt, phir connection-mrityu, phir
     * beforePoll (chuppi chetaavni), phir server requests (pehle jawab do
     * taaki codex atke nahi), phir ek notification — preScopeFilter aur
     * turn scope se chhan kar onNote ko. Hooks true dein toh turn pura.
     * Deadline par bina pura hue interrupt + retire.
     */
    private suspend fun driveTurn(
        result: CodexTurnResult,
        clientSnapshot: CodexAppServerClient?,
        turnTimeoutSeconds: Double,
        notificationPollTimeoutSeconds: Double,
        timeoutLabel: String,
        beforePoll: (() -> Boolean)? = null,
        onServerRequest: suspend (JsonObject) -> Boolean,
        onNote: (JsonObject, String) -> Boolean,
        preScopeFilter: ((JsonObject, String) -> Boolean)? = null,
        acceptFinalTextAtDeadline: Boolean = false,
    ) {
        val deadlineNanos = System.nanoTime() + (turnTimeoutSeconds * 1e9).toLong()
        var turnComplete = false
        while (System.nanoTime() < deadlineNanos && !turnComplete) {
            if (interruptRequested) {
                issueInterrupt(result.turnId)
                result.interrupted = true
                break
            }
            if (connectionDied(result, clientSnapshot)) break
            if (beforePoll != null && beforePoll()) break
            val activeClient = clientSnapshot ?: break
            val sreq = activeClient.takeServerRequest(0.0)
            if (sreq != null) {
                try {
                    turnComplete = onServerRequest(sreq)
                } catch (e: CodexAppServerTransportException) {
                    retire(result, formatErrorWithDiagnostics("codex app-server request response failed", e))
                    break
                }
                continue
            }
            val note = activeClient.takeNotification(notificationPollTimeoutSeconds) ?: continue
            val method = note.stringField("method") ?: ""
            if (preScopeFilter != null && !preScopeFilter(note, method)) continue
            if (!notificationBelongsToTurn(note, threadId, result.turnId)) {
                debugLog("ignoring foreign codex notification: method=$method")
                continue
            }
            turnComplete = onNote(note, method)
        }

        if (acceptFinalTextAtDeadline && !turnComplete && !result.interrupted &&
            result.finalText.isNotEmpty() && result.error == null
        ) {
            debugLog(
                "codex app-server turn reached deadline after a completed assistant message but before " +
                    "turn/completed; accepting the assistant text as the terminal response",
            )
            turnComplete = true
        }

        if (!turnComplete && !result.interrupted) {
            issueInterrupt(result.turnId)
            result.interrupted = true
            if (result.error == null) {
                result.error = formatErrorWithDiagnostics(
                    "$timeoutLabel timed out after ${turnTimeoutSeconds}s",
                    null,
                )
            }
            result.shouldRetire = true
        }
    }

    private suspend fun issueInterrupt(turnId: String?) {
        val activeClient = client ?: return
        val tid = threadId ?: return
        if (turnId == null) return
        try {
            activeClient.request(
                "turn/interrupt",
                buildJsonObject {
                    put("threadId", tid)
                    put("turnId", turnId)
                },
                timeoutSeconds = 5.0,
            )
        } catch (e: CodexAppServerException) {
            // "koi active turn nahi" thik hai — turn pehle hi pura ho gaya.
            debugLog("turn/interrupt non-fatal: ${e.message}")
        } catch (e: CodexAppServerTimeoutException) {
            debugLog("turn/interrupt timed out")
        }
    }

    /**
     * Codex server request (approval / elicitation) ka jawab Hermes ke
     * approval pravah se. Permission escalations hamesha decline (user ne
     * apna profile host ke codex config me chuna hai); agyaat methods ko
     * JSON-RPC error taaki codex atke nahi.
     */
    private suspend fun handleServerRequest(req: JsonObject) {
        val activeClient = client ?: return
        val method = req.stringField("method") ?: ""
        val rid = req["id"]
        val params = req["params"] as? JsonObject ?: JsonObject(emptyMap())
        if (rid == null || rid is JsonNull) return
        when (method) {
            "item/commandExecution/requestApproval" ->
                activeClient.respond(rid, buildJsonObject { put("decision", decideExecApproval(params)) })
            "item/fileChange/requestApproval" ->
                activeClient.respond(rid, buildJsonObject { put("decision", decideApplyPatchApproval(params)) })
            "item/permissions/requestApproval" ->
                activeClient.respond(rid, buildJsonObject { put("decision", "decline") })
            "mcpServer/elicitation/request" ->
                activeClient.respond(rid, respondElicitation(params))
            else -> {
                debugLog("Unknown codex server request: $method")
                activeClient.respondError(rid, -32601, "Unsupported method: $method")
            }
        }
    }

    /** MCP elicitation: apna hermes-tools server auto-accept (runtime chalu karna hi opt-in hai); baaki decline. */
    private fun respondElicitation(params: JsonObject): JsonObject {
        val action = if ((params.stringField("serverName") ?: "") == HERMES_TOOLS_MCP_SERVER_NAME) "accept" else "decline"
        return buildJsonObject {
            put("action", action)
            put("content", JsonNull)
            put("_meta", JsonNull)
        }
    }

    /**
     * Sirf protocol routing: auto-approve, gate na ho toh fail-closed,
     * warna prompt() se poochho. Approval mode/timeout ka faisla upar
     * (runtime) hota hai; yaha config dobara mat padho.
     */
    private suspend fun runApprovalCallback(
        autoApprove: Boolean,
        prompt: () -> Pair<String, String>,
        logLabel: String,
    ): String {
        if (autoApprove) return "accept"
        val gate = approvalGate ?: return "decline"
        val (command, description) = prompt()
        return try {
            val choice = gate.decide(command, description, allowPermanent = false)
            approvalChoiceToCodexDecision(choice)
        } catch (e: Exception) {
            debugLog("approval gate raised on $logLabel: ${e.message}")
            "decline"
        }
    }

    private suspend fun decideExecApproval(params: JsonObject): String {
        fun prompt(): Pair<String, String> {
            // cwd codex ki taraf se Optional hai; prompt kabhi khaali na ho.
            val effectiveCwd = params.stringField("cwd")?.ifEmpty { null } ?: cwd.ifEmpty { "<unknown>" }
            var description = "Codex requests exec in $effectiveCwd"
            params.stringField("reason")?.let { description += " — $it" }
            return (params.stringField("command") ?: "") to description
        }
        return runApprovalCallback(requestRouting.autoApproveExec, ::prompt, "exec request")
    }

    private suspend fun decideApplyPatchApproval(params: JsonObject): String {
        fun prompt(): Pair<String, String> {
            // Params me sirf reason + grantRoot hota hai; changeset
            // trackPendingFileChange se aata hai.
            val reason = params.stringField("reason")
            val grantRoot = params.stringField("grantRoot")
            val changeSummary = pendingFileChanges[params.stringField("itemId") ?: ""]?.ifEmpty { null }
            val parts = listOfNotNull(
                reason,
                changeSummary,
                grantRoot?.let { "grants write to $it" },
            )
            val detail = changeSummary ?: reason
            return (
                if (detail != null) "apply_patch: $detail" else "apply_patch"
                ) to (
                if (parts.isNotEmpty()) parts.joinToString("; ") else "Codex requests to apply a patch"
                )
        }
        return runApprovalCallback(requestRouting.autoApproveApplyPatch, ::prompt, "apply_patch")
    }

    /** fileChange items ko track karo taaki apply_patch prompt me changeset dikh sake. */
    private fun trackPendingFileChange(note: JsonObject) {
        val method = note.stringField("method") ?: ""
        val item = (note["params"] as? JsonObject)?.get("item") as? JsonObject ?: return
        val itemId = item.stringField("id") ?: ""
        if (item.stringField("type") != "fileChange" || itemId.isEmpty()) return
        when (method) {
            "item/completed" -> pendingFileChanges.remove(itemId)
            "item/started" -> pendingFileChanges[itemId] = summarizeFileChanges(item["changes"] as? JsonArray)
        }
    }

    companion object {
        // Phir se shuru hue thread ka tier agyaat hai — pehla turn Hermes ka
        // tier bhejega, chahe woh saaf karne wala null hi kyu na ho.
        private val TIER_UNKNOWN = Any()
    }
}

/**
 * Token upyog (thread/tokenUsage/updated, turn/completed nahi) aur
 * compaction seema (naye builds par contextCompaction item, purano par
 * thread/compacted) ko CodexTurnResult me bharo.
 */
private fun applyAccountingNotification(result: CodexTurnResult, note: JsonObject) {
    val method = note.stringField("method") ?: ""
    val params = note["params"] as? JsonObject ?: return
    if (method == "thread/tokenUsage/updated") {
        val tokenUsage = params["tokenUsage"] as? JsonObject
        if (tokenUsage != null) {
            val last = tokenUsage["last"]
            if (last is JsonObject) result.tokenUsageLast = last
            val window = (tokenUsage["modelContextWindow"] as? JsonPrimitive)?.intOrNull
            if (window != null && window > 0) result.modelContextWindow = window
        }
        return
    }
    val item = if (method in setOf("item/started", "item/completed")) params["item"] as? JsonObject else null
    if (method == "thread/compacted" || item?.stringField("type") == "contextCompaction") {
        result.compacted = true
        result.threadId = params.stringField("threadId") ?: result.threadId
        result.turnId = params.stringField("turnId") ?: result.turnId
    }
}
