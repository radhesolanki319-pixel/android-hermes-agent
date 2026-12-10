package com.hermes.agent.tools.environments

import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Managed Modal environment backed by tool-gateway — asal
 * `tools/environments/managed_modal.py` (`ManagedModalEnvironment`) ka Android roop.
 * PARITY_LIST §6c, line 231.
 *
 * Asal niyam (yaha bhi):
 * - Base `execute()` ko override karta hai: tool-gateway command preparation, CWD
 *   tracking aur env-snapshot management server-side karta hai, isliye base ka
 *   `_wrap_command` / `_wait_for_process` / snapshot machinery nahi chalta.
 * - Exec flow: `POST /v1/sandboxes/{id}/execs` (execId ke saath) → turant final ho
 *   toh wahi; warna poll loop (`GET .../execs/{id}`) jab tak terminal status
 *   (completed/failed/cancelled/timeout) na aaye; interrupt par cancel + 130;
 *   deadline (`timeout + 10s` grace) par cancel + 124.
 * - Create: `POST /v1/sandboxes` (image/cwd/cpu/memoryMiB/timeoutMs/idleTimeoutMs/
 *   persistentFilesystem/logicalKey + optional diskMiB, `x-idempotency-key` header).
 * - Cleanup: `POST /v1/sandboxes/{id}/terminate` (`snapshotBeforeTerminate`).
 * - Error format: JSON `error`/`message`/`code`, warna poora JSON, warna text,
 *   warna `HTTP <code>`.
 *
 * Android roop / transport seam:
 * - Saare HTTP calls [ManagedModalHttp] ke peeche hain (asal `requests` ki jagah);
 *   gateway resolution [ManagedToolGatewayResolver] ke peeche hai (asal
 *   `resolve_managed_tool_gateway` ki jagah). HermesApp inhe OkHttp client +
 *   configured gateway se jodega; token Keystore/config se aayega, code me koi
 *   key nahi. Logic seam se independent hai aur oracle se asal Python ke khilaf
 *   jaancha gaya hai.
 * - `runBash()` yaha kabhi nahi chalta (execute override karta hai) — isliye woh
 *   seedha UnsupportedOperationException deta hai.
 */

/** Terminal exec statuses — asal `_TERMINAL_EXEC_STATUSES`. */
val MANAGED_MODAL_TERMINAL_STATUSES: Set<String> = setOf("completed", "failed", "cancelled", "timeout")

/** Client-side grace — asal `_CLIENT_TIMEOUT_GRACE_SECONDS`. */
const val MANAGED_MODAL_TIMEOUT_GRACE_SECONDS: Double = 10.0

/** Tool gateway — asal `resolve_managed_tool_gateway("modal")` ka natija. */
data class ManagedGateway(val gatewayOrigin: String, val nousUserToken: String)

/** Gateway resolution ka seam (HermesApp configured gateway se jodega). */
fun interface ManagedToolGatewayResolver {
    fun resolve(kind: String): ManagedGateway?
}

/** HTTP timeout — `requests` int timeout dono taraf lagta hai, tuple alag-alag. */
data class HttpTimeout(val connectSeconds: Double, val readSeconds: Double) {
    companion object {
        fun seconds(value: Double) = HttpTimeout(value, value)
    }
}

/**
 * HTTP response — `jsonBody` parsed JSON hai (Map/List/String/Number/Boolean);
 * `jsonParseFailed` tabhi true jab body valid JSON hi na ho (asal `response.json()`
 * ka raise). `jsonError` parse error ka message hai.
 */
data class ManagedModalHttpResponse(
    val statusCode: Int,
    val text: String,
    val jsonBody: Any? = null,
    val jsonParseFailed: Boolean = false,
    val jsonError: String? = null,
)

/** HTTP transport ka seam — asal `requests.request(...)` ki jagah. */
interface ManagedModalHttp {
    fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        jsonBody: Map<String, Any?>?,
        timeout: HttpTimeout,
    ): ManagedModalHttpResponse
}

/** Python truthiness — `_format_error` ki `or` chain ke liye. */
fun managedPythonTruthy(v: Any?): Boolean = when (v) {
    null -> false
    is Boolean -> v
    is Number -> v.toDouble() != 0.0
    is String -> v.isNotEmpty()
    is Collection<*> -> v.isNotEmpty()
    is Map<*, *> -> v.isNotEmpty()
    else -> true
}

fun anyToJsonElement(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is Boolean -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v.toDouble())
    is String -> JsonPrimitive(v)
    is List<*> -> JsonArray(v.map { anyToJsonElement(it) })
    is Map<*, *> -> JsonObject(v.entries.associate { (k, vv) -> k.toString() to anyToJsonElement(vv) })
    else -> JsonPrimitive(v.toString())
}

fun managedJsonDump(v: Any?): String = Json.encodeToString(JsonElement.serializer(), anyToJsonElement(v))

/** Asal `_coerce_number()`: null/invalid → default (bool 1.0/0.0 hota hai). */
fun coerceManagedNumberOrNull(value: Any?): Double? {
    if (value == null) return null
    return try {
        when (value) {
            is Number -> value.toDouble()
            is String -> value.toDouble()
            is Boolean -> if (value) 1.0 else 0.0
            else -> null
        }
    } catch (_: Exception) {
        null
    }
}

fun coerceManagedNumber(value: Any?, default: Double): Double =
    coerceManagedNumberOrNull(value) ?: default

/** Asal `_request_timeout_env()`: env value > 0 ho toh wahi, warna default. */
fun managedModalRequestTimeoutEnv(name: String, default: Double, env: Map<String, String> = System.getenv()): Double {
    val value = coerceManagedNumber(env[name], default)
    return if (value > 0) value else default
}

/** Asal `_result()`. */
fun managedModalResult(output: String, returncode: Int = 1): Map<String, Any?> =
    mapOf("output" to output, "returncode" to returncode)

/**
 * Asal `ManagedModalEnvironment._result_from_body()`: terminal status ho toh final
 * result dict, warna null.
 */
fun managedModalResultFromBody(body: Map<String, Any?>): Map<String, Any?>? {
    val status = body["status"] as? String
    if (status in MANAGED_MODAL_TERMINAL_STATUSES) {
        return managedModalResult(
            body["output"] as? String ?: "",
            (body["returncode"] as? Number)?.toInt() ?: 1,
        )
    }
    return null
}

/** Asal `ManagedModalEnvironment._format_error()`. */
fun formatManagedModalError(prefix: String, response: ManagedModalHttpResponse): String {
    if (!response.jsonParseFailed) {
        val payload = response.jsonBody
        if (payload is Map<*, *>) {
            val message = listOf(payload["error"], payload["message"], payload["code"])
                .firstOrNull { managedPythonTruthy(it) }
            if (message is String && message.isNotEmpty()) return "$prefix: $message"
            return "$prefix: ${managedJsonDump(payload)}"
        }
    }
    val text = response.text.trim()
    return if (text.isNotEmpty()) "$prefix: $text" else "$prefix: HTTP ${response.statusCode}"
}

/**
 * Gateway-owned Modal sandbox with Hermes-compatible execute/cleanup.
 *
 * Constructor turant gateway resolve + sandbox create karta hai (asal `__init__`
 * jaisa). Host credential-file passthrough ho toh ValueError (asal jaisa).
 */
class ManagedModalEnvironment(
    image: String,
    cwd: String = "/root",
    timeout: Int = 60,
    modalSandboxKwargs: Map<String, Any?>? = null,
    persistentFilesystem: Boolean = true,
    taskId: String = "default",
    val http: ManagedModalHttp,
    gatewayResolver: ManagedToolGatewayResolver = ManagedToolGatewayResolver { null },
    private val credentialMounts: () -> List<Map<String, String>> = { emptyList() },
    hostEnv: Map<String, String> = System.getenv(),
    private val sleepFn: (Long) -> Unit = { Thread.sleep(it) },
    private val monotonicFn: () -> Double = { System.nanoTime() / 1e9 },
    hermesHome: File? = null,
    passthroughPolicy: PassthroughPolicy = NoPassthroughPolicy,
    sudoSource: SudoPasswordSource = HeadlessSudoPasswordSource,
) : BaseEnvironment(
    cwd = cwd,
    timeout = timeout,
    hermesHome = hermesHome,
    passthroughPolicy = passthroughPolicy,
    sudoSource = sudoSource,
) {
    override val stdinMode: String = "payload"

    val connectTimeoutSeconds: Double
    val pollReadTimeoutSeconds: Double
    val cancelReadTimeoutSeconds: Double
    private val gatewayOrigin: String
    private val nousUserToken: String
    private val taskIdValue = taskId
    private val persistent = persistentFilesystem
    private val imageValue = image
    private val sandboxKwargs: Map<String, Any?> = (modalSandboxKwargs ?: emptyMap()).toMap()
    private val createIdempotencyKey: String = UUID.randomUUID().toString()
    private var sandboxId: String? = null

    init {
        connectTimeoutSeconds = managedModalRequestTimeoutEnv(
            "TERMINAL_MANAGED_MODAL_CONNECT_TIMEOUT_SECONDS", 1.0, hostEnv,
        )
        pollReadTimeoutSeconds = managedModalRequestTimeoutEnv(
            "TERMINAL_MANAGED_MODAL_POLL_READ_TIMEOUT_SECONDS", 5.0, hostEnv,
        )
        cancelReadTimeoutSeconds = managedModalRequestTimeoutEnv(
            "TERMINAL_MANAGED_MODAL_CANCEL_READ_TIMEOUT_SECONDS", 5.0, hostEnv,
        )
        // Managed Modal host credential files ko sync/mount nahi karta.
        val mounts = try {
            credentialMounts()
        } catch (_: Exception) {
            null
        }
        if (mounts != null && mounts.isNotEmpty()) {
            throw IllegalArgumentException(
                "Managed Modal does not support host credential-file passthrough. " +
                    "Use TERMINAL_MODAL_MODE=direct when skills or config require " +
                    "credential files inside the sandbox.",
            )
        }
        val gateway = gatewayResolver.resolve("modal")
            ?: throw IllegalArgumentException("Managed Modal requires a configured tool gateway and Nous user token")
        gatewayOrigin = gateway.gatewayOrigin.trimEnd('/')
        nousUserToken = gateway.nousUserToken
        sandboxId = createSandbox()
    }

    private fun requireSandboxId(): String =
        sandboxId ?: throw RuntimeException("Managed Modal sandbox is not attached")

    private fun managedRequest(
        method: String,
        path: String,
        json: Map<String, Any?>? = null,
        timeout: HttpTimeout,
        extraHeaders: Map<String, String>? = null,
    ): ManagedModalHttpResponse {
        val headers = mutableMapOf(
            "Authorization" to "Bearer $nousUserToken",
            "Content-Type" to "application/json",
        )
        if (extraHeaders != null) headers.putAll(extraHeaders)
        return http.request(method, gatewayOrigin + path, headers, json, timeout)
    }

    /** Asal `_create_sandbox()`. */
    fun createSandbox(): String {
        val kw = sandboxKwargs
        val cpu = coerceManagedNumber(kw["cpu"], 1.0)
        val memoryRaw = if (kw.containsKey("memoryMiB")) kw["memoryMiB"] else kw["memory"]
        val memory = coerceManagedNumber(memoryRaw, 5120.0)
        val diskRaw = if (kw.containsKey("ephemeral_disk")) kw["ephemeral_disk"] else kw["diskMiB"]
        val disk = coerceManagedNumberOrNull(diskRaw)
        val createPayload = mutableMapOf<String, Any?>(
            "image" to imageValue,
            "cwd" to cwd,
            "cpu" to cpu,
            "memoryMiB" to memory,
            "timeoutMs" to 3_600_000,
            "idleTimeoutMs" to maxOf(300_000, timeout * 1000),
            "persistentFilesystem" to persistent,
            "logicalKey" to taskIdValue,
        )
        if (disk != null) createPayload["diskMiB"] = disk
        val response = managedRequest(
            "POST",
            "/v1/sandboxes",
            json = createPayload,
            timeout = HttpTimeout.seconds(60.0),
            extraHeaders = mapOf("x-idempotency-key" to createIdempotencyKey),
        )
        if (response.statusCode >= 400) {
            throw RuntimeException(formatManagedModalError("Managed Modal create failed", response))
        }
        if (response.jsonParseFailed) {
            throw RuntimeException(response.jsonError ?: "Invalid JSON")
        }
        val sandboxIdValue = (response.jsonBody as? Map<*, *>)?.get("id")
        if (sandboxIdValue !is String || sandboxIdValue.isEmpty()) {
            throw RuntimeException("Managed Modal create did not return a sandbox id")
        }
        return sandboxIdValue
    }

    /**
     * Asal `execute()` (base ko override): gateway commands explicitly chalata hai
     * (shell background rewriting nahi) aur remote result ek payload me lautata hai.
     */
    override fun execute(
        command: String,
        cwd: String,
        timeout: Int?,
        stdinData: String?,
        rewriteCompoundBackground: Boolean,
        boundedCapture: Boolean,
        yieldHandler: ((EnvProcessHandle, String) -> Map<String, Any?>?)?,
    ): MutableMap<String, Any?> {
        // Signature parity ke liye — gateway yaha streaming-time bounding nahi karta.
        @Suppress("UNUSED_PARAMETER")
        val unusedRewrite = rewriteCompoundBackground
        @Suppress("UNUSED_PARAMETER")
        val unusedBounded = boundedCapture
        @Suppress("UNUSED_PARAMETER")
        val unusedYield = yieldHandler
        val (preparedCommand, sudoStdin) = prepareCommand(command)
        var execCommand = preparedCommand ?: command
        if (sudoStdin != null) {
            // Sudo ko shell pipe se feed karo: transport me direct stdin piping nahi hai.
            execCommand = "printf '%s\\n' ${shellQuote(sudoStdin.trimEnd())} | $execCommand"
        }
        val effectiveTimeout = if (timeout != null && timeout != 0) timeout else this.timeout
        val execId = UUID.randomUUID().toString()
        val payload = mutableMapOf<String, Any?>(
            "execId" to execId,
            "command" to execCommand,
            "cwd" to cwd.ifEmpty { this.cwd },
            "timeoutMs" to (effectiveTimeout * 1000),
        )
        if (stdinData != null) payload["stdinData"] = stdinData
        val response: ManagedModalHttpResponse
        val body: Map<String, Any?>?
        try {
            response = managedRequest(
                "POST",
                "/v1/sandboxes/${requireSandboxId()}/execs",
                json = payload,
                timeout = HttpTimeout.seconds(10.0),
            )
            if (response.statusCode < 400) {
                if (response.jsonParseFailed) throw RuntimeException(response.jsonError ?: "Invalid JSON")
                body = response.jsonBody as? Map<String, Any?>
            } else {
                body = null
            }
        } catch (e: Exception) {
            return managedModalResult("Managed Modal exec failed: $e").toMutableMap()
        }
        if (body == null) {
            return managedModalResult(formatManagedModalError("Managed Modal exec failed", response)).toMutableMap()
        }
        managedModalResultFromBody(body)?.let { return it.toMutableMap() }
        if (body["execId"] != execId) {
            return managedModalResult("Managed Modal exec start did not return the expected exec id").toMutableMap()
        }
        val deadline = monotonicFn() + effectiveTimeout + MANAGED_MODAL_TIMEOUT_GRACE_SECONDS
        val activityState = ActivityState(lastTouchMono = monotonicFn(), startMono = monotonicFn())
        while (true) {
            if (InterruptState.isInterrupted()) {
                cancelExec(execId)
                return managedModalResult("[Command interrupted - Modal sandbox exec cancelled]", 130).toMutableMap()
            }
            try {
                pollExec(execId)?.let { return it.toMutableMap() }
            } catch (e: Exception) {
                return managedModalResult("Managed Modal exec failed: $e").toMutableMap()
            }
            if (monotonicFn() >= deadline) {
                cancelExec(execId)
                return managedModalResult(
                    "Managed Modal exec timed out after ${effectiveTimeout}s",
                    124,
                ).toMutableMap()
            }
            try {
                touchActivityIfDue(activityState, "modal command running")
            } catch (_: Exception) {
            }
            sleepFn(250)
        }
    }

    /** Asal `_poll_exec()`: final result ho toh wahi, warna null (poll jaari rakho). */
    fun pollExec(execId: String): Map<String, Any?>? {
        val response = try {
            managedRequest(
                "GET",
                "/v1/sandboxes/${requireSandboxId()}/execs/$execId",
                timeout = HttpTimeout(connectTimeoutSeconds, pollReadTimeoutSeconds),
            )
        } catch (e: Exception) {
            return managedModalResult("Managed Modal exec poll failed: $e")
        }
        if (response.statusCode == 404) return managedModalResult("Managed Modal exec not found")
        if (response.statusCode >= 400) {
            return managedModalResult(formatManagedModalError("Managed Modal exec poll failed", response))
        }
        if (response.jsonParseFailed) throw RuntimeException(response.jsonError ?: "Invalid JSON")
        val body = response.jsonBody as? Map<String, Any?>
            ?: throw RuntimeException("Invalid exec poll body")
        return managedModalResultFromBody(body)
    }

    /** Asal `_cancel_exec()`: fail ho toh sirf warning (yaha chup-chaap). */
    fun cancelExec(execId: String) {
        try {
            managedRequest(
                "POST",
                "/v1/sandboxes/${requireSandboxId()}/execs/$execId/cancel",
                timeout = HttpTimeout(connectTimeoutSeconds, cancelReadTimeoutSeconds),
            )
        } catch (_: Exception) {
        }
    }

    override fun runBash(
        cmdString: String,
        login: Boolean,
        timeout: Int,
        stdinData: String?,
    ): EnvProcessHandle {
        // Python: BaseEnvironment._run_bash raises NotImplementedError with this text.
        throw UnsupportedOperationException(
            "ManagedModalEnvironment must implement _run_bash()",
        )
    }

    override fun cleanup() {
        val id = sandboxId ?: return
        try {
            managedRequest(
                "POST",
                "/v1/sandboxes/$id/terminate",
                json = mapOf("snapshotBeforeTerminate" to persistent),
                timeout = HttpTimeout.seconds(60.0),
            )
        } catch (_: Exception) {
        }
        sandboxId = null
    }
}
