package com.hermes.agent.agent

import android.util.Log
import com.hermes.agent.providers.ChatCompletionRequest
import com.hermes.agent.providers.ChatCompletionResponse
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * LLM execution middleware — §1 PARITY_LIST wala hissa.
 *
 * Asal roop: `hermes_cli/middleware.py` (poora contract) +
 * `hermes_cli/plugins_dispatch.py` ke `invoke_middleware` /
 * `has_middleware` / `_report_hook_failure` (registry wala hissa) +
 * call sites `agent/turn_api_request.py` (LLM request middleware,
 * har API prayas se pehle) aur `agent/turn_api_call.py` (LLM
 * execution middleware, asal provider call ke chaaro ore) aur
 * `agent/tool_executor.py` / `model_tools.py` (tool wale dono
 * roop — request middleware badle hue args gate/approval/execution
 * se PEHLE deta hai, execution middleware authorized dispatch ko
 * lapet-ta hai).
 *
 * Observer hooks sirf khabar dete hain; middleware vyavhaar
 * BADAL sakta hai — request ko dobara likh karke, ya asal
 * execution callback ko lapet karke. Chaar kismein (asal
 * [MiddlewareKinds.VALID] hu-ba-hu):
 *
 * 1. **llm_request** — provider kwargs (yaha [ChatCompletionRequest])
 *    bhejne se pehle: har darj middleware kram se chalta hai; jo
 *    [MiddlewareRewrite] lautaye, usi ka payload agle ko dikhta hai
 *    (rewrites compose hote hain); trace me source/reason/name
 *    darj hota hai (kuch na mile toh `{"source": "plugin"}`).
 * 2. **llm_execution** — asal model call ke chaaro ore ki chain:
 *    pehle darj = sabse bahar wala frame. Har frame `nextCall()`
 *    zyada se zyada EK baar bula sakta hai (dusri baar contract
 *    violation hai — downstream dobara nahi chalta). Frame chahe
 *    toh payload badal kar aage bheje, natija badal kar lautaye,
 *    ya nextCall bulaye hi na (short-circuit — usi ka natija
 *    final). Neeche (downstream) se aayi galti frame ke
 *    skip-niyam se kabhi nahi nigalti — woh jaisi ki waisi upar
 *    uthti hai. Frame ki APNI galti par: warn-once report, phir
 *    next pehle hi safal ho chuka ho toh wahi natija, next bula
 *    ho par safal na hua ho toh galti aage, warna frame skip
 *    karke chain aage badhti hai (skip-and-continue).
 * 3. **tool_request** — tool args (yaha [JsonObject]) ke liye
 *    wahi request wala kram.
 * 4. **tool_execution** — tool dispatch ke chaaro ore wahi
 *    execution wali chain (natija yaha result string hai).
 *
 * Registry ([MiddlewareRegistry]) asal PluginManager ke
 * `_middleware` store ka roop hai: kind-wise kram-wali list,
 * `has_middleware` gate, aur galti ki warn-once report (asal
 * `_report_hook_failure` — ek hi (kind, callback, galti) par
 * pehli baar WARNING, phir DEBUG; taaki kharaab callback har
 * call par log na bhare). Plugin taraf ka `ctx.register_middleware`
 * is registry par hi darj karega — woh hissa §12 plugin kaam ke
 * saath aayega (PluginRegistry ki KDoc me bhi wahi likha hai);
 * abhi registry HermesApp se wire hai aur app ke andar se darj
 * ho sakta hai.
 *
 * Android wale farak (asal se, saaf likhe):
 * - Payload Python me `dict` hai jo deepcopy hokar har callback
 *   ko milta hai (in-place badlav leak nahi hota). Yaha payload
 *   immutable hain ([ChatCompletionRequest] data class,
 *   [JsonObject] immutable) — isliye copy ki zaroorat hi nahi;
 *   badlav sirf naye payload lautane se hota hai, jo asal ke
 *   "returned dict hi jeet-ta hai" niyam se hu-ba-hu milta hai.
 * - `apply_tool_request_middleware` ka pehla charan asal me
 *   nemo-relay ke intercepts hain (`agent/relay_runtime`) — is
 *   app me relay runtime hai hi nahi, isliye woh charan yaha
 *   nahi hai; plugin middleware wala hissa hu-ba-hu hai.
 * - Execution chain yaha `suspend` hai (asal sync hai) — model
 *   aur tool dono calls is app me coroutine me chalte hain.
 *   CancellationException chain se hamesha bina lapete guzarti
 *   hai (structured concurrency ka niyam; Python me iska koi
 *   roop nahi).
 * - Callbacks ke naam: asal `__module__`/`__qualname__` ki jagah
 *   darj ke samay ka naam (na diya jaye toh callback class ka
 *   simple naam) — warn-once key aur single-use sandesh yahi
 *   istemal karte hain.
 * - Context ([MiddlewareContext]) me wohi fields hain jo asal
 *   call sites kwargs me bhejte hain; jo pehchan is app me hai
 *   hi nahi (task_id / turn_id / api_request_id) woh khaali
 *   rehti hain, jhooth nahi banti.
 */

/** Middleware ki kismein + schema versions (asal constants hu-ba-hu). */
object MiddlewareKinds {
    const val TOOL_REQUEST = "tool_request"
    const val TOOL_EXECUTION = "tool_execution"
    const val LLM_REQUEST = "llm_request"
    const val LLM_EXECUTION = "llm_execution"

    /** Asal `VALID_MIDDLEWARE` — darj inhi chaar par hota hai. */
    val VALID: Set<String> = setOf(TOOL_REQUEST, TOOL_EXECUTION, LLM_REQUEST, LLM_EXECUTION)

    /** Asal `OBSERVER_SCHEMA_VERSION`. */
    const val OBSERVER_SCHEMA_VERSION = "hermes.observer.v1"

    /** Asal `MIDDLEWARE_SCHEMA_VERSION`. */
    const val MIDDLEWARE_SCHEMA_VERSION = "hermes.middleware.v1"
}

/**
 * Ek middleware call ka context — asal call sites ke kwargs ka
 * roop (turn_api_request/turn_api_call: task_id, turn_id,
 * api_request_id, session_id, platform, model, provider,
 * base_url, api_mode, api_call_count; tool wale: tool_call_id
 * aadi). Jo field is app me maujood nahi woh khaali rehta hai.
 */
data class MiddlewareContext(
    val sessionId: String = "",
    val platform: String = "",
    val model: String = "",
    val provider: String = "",
    val baseUrl: String = "",
    val apiMode: String = "",
    /** Is turn me ab tak ki API koshishein (asal `api_call_count`). */
    val apiCallCount: Int = 0,
    val taskId: String = "",
    val turnId: String = "",
    val apiRequestId: String = "",
    val toolCallId: String = "",
    /**
     * Request middleware ka trace — asal me LLM execution
     * middleware ko `middleware_trace` kwarg se milta hai.
     */
    val middlewareTrace: List<Map<String, String>> = emptyList(),
    /** Aage ke fields ke liye khula hissa (asal **kwargs jaisa). */
    val extras: Map<String, Any?> = emptyMap()
) {
    /** Asal `observer_payload()` — telemetry schema version ke saath. */
    fun observerPayload(): Map<String, Any?> {
        val payload = LinkedHashMap<String, Any?>()
        payload["session_id"] = sessionId
        payload["platform"] = platform
        payload["model"] = model
        payload["provider"] = provider
        payload["base_url"] = baseUrl
        payload["api_mode"] = apiMode
        payload["api_call_count"] = apiCallCount
        payload["task_id"] = taskId
        payload["turn_id"] = turnId
        payload["api_request_id"] = apiRequestId
        payload["tool_call_id"] = toolCallId
        if (middlewareTrace.isNotEmpty()) {
            payload["middleware_trace"] = middlewareTrace
        }
        for ((key, value) in extras) payload[key] = value
        payload["telemetry_schema_version"] = MiddlewareKinds.OBSERVER_SCHEMA_VERSION
        return payload
    }

    /** Asal `middleware_payload()` — observer + middleware schema version. */
    fun middlewarePayload(): Map<String, Any?> {
        val payload = LinkedHashMap<String, Any?>(observerPayload())
        payload["middleware_schema_version"] = MiddlewareKinds.MIDDLEWARE_SCHEMA_VERSION
        return payload
    }
}

/**
 * Request middleware ka natija — asal `RequestMiddlewareResult`.
 * [changed] tabhi sach hai jab trace khaali na ho (asal niyam:
 * har qabool rewrite ek trace entry deta hai).
 */
data class RequestMiddlewareResult<T>(
    val payload: T,
    val originalPayload: T,
    val changed: Boolean = false,
    val trace: List<Map<String, String>> = emptyList()
)

/**
 * Ek request middleware ka rewrite — asal me callback
 * `{payload_key: {...}, source?, reason?, name?}` dict lautata
 * hai; yaha wahi chaar hisse type ke saath. Callback `null`
 * lautaye toh koi badlav nahi (asal: dict na mile ya payload
 * key na ho toh woh result ude jaata hai — trace bhi nahi banta).
 */
data class MiddlewareRewrite<T>(
    val payload: T,
    val source: String? = null,
    val reason: String? = null,
    val name: String? = null
)

/** LLM request middleware ko mila hua haath (asal kwargs ka roop). */
class LlmRequestCall(
    /** Abhi ka (pichle rewrites ke baad wala) payload. */
    val request: ChatCompletionRequest,
    /** Chain se pehle ka asal payload — kabhi nahi badalta. */
    val originalRequest: ChatCompletionRequest,
    val context: MiddlewareContext
)

/** Tool request middleware ko mila hua haath. */
class ToolRequestCall(
    val toolName: String,
    /** Abhi ka (pichle rewrites ke baad wala) args. */
    val args: JsonObject,
    /** Chain se pehle ka asal args — kabhi nahi badalta. */
    val originalArgs: JsonObject,
    val context: MiddlewareContext
)

/**
 * LLM execution middleware ko mila hua haath — asal kwargs +
 * `next_call` ka roop. [nextCall] zyada se zyada ek baar chal
 * sakta hai; dusri baar contract violation ki galti uthegi.
 */
class LlmExecutionCall internal constructor(
    /** Is frame ka payload (bahar wale frame ne badla ho sakta hai). */
    val request: ChatCompletionRequest,
    /** Chain se pehle ka asal payload — har frame ko wahi milta hai. */
    val originalRequest: ChatCompletionRequest,
    val context: MiddlewareContext,
    private val nextFrame: suspend (ChatCompletionRequest) -> ChatCompletionResponse
) {
    /**
     * Downstream chalao — payload diya jaye toh usi se, warna is
     * frame wale [request] se (asal `next_call(next_payload=None)`
     * wala niyam).
     */
    suspend fun nextCall(nextRequest: ChatCompletionRequest? = null): ChatCompletionResponse =
        nextFrame(nextRequest ?: request)
}

/** Tool execution middleware ko mila hua haath (natija result string hai). */
class ToolExecutionCall internal constructor(
    val toolName: String,
    /** Is frame ka args (bahar wale frame ne badla ho sakta hai). */
    val args: JsonObject,
    /** Chain se pehle ka asal args — har frame ko wahi milta hai. */
    val originalArgs: JsonObject,
    val context: MiddlewareContext,
    private val nextFrame: suspend (JsonObject) -> String
) {
    /** Downstream chalao — args diya jaye toh usi se, warna is frame wale [args] se. */
    suspend fun nextCall(nextArgs: JsonObject? = null): String =
        nextFrame(nextArgs ?: args)
}

/** LLM request middleware — badlav ho toh [MiddlewareRewrite], warna null. */
fun interface LlmRequestMiddleware {
    fun apply(call: LlmRequestCall): MiddlewareRewrite<ChatCompletionRequest>?
}

/** Tool request middleware — badlav ho toh [MiddlewareRewrite], warna null. */
fun interface ToolRequestMiddleware {
    fun apply(call: ToolRequestCall): MiddlewareRewrite<JsonObject>?
}

/** LLM execution middleware — asal call ko [LlmExecutionCall.nextCall] se lapet-ta hai. */
fun interface LlmExecutionMiddleware {
    suspend fun execute(call: LlmExecutionCall): ChatCompletionResponse
}

/** Tool execution middleware — asal dispatch ko [ToolExecutionCall.nextCall] se lapet-ta hai. */
fun interface ToolExecutionMiddleware {
    suspend fun execute(call: ToolExecutionCall): String
}

/**
 * Darj ka lease — asal `PluginRegistration` ka roop: [remove]
 * bulane par callback registry se hat jata hai.
 */
class MiddlewareRegistration internal constructor(
    private val onRemove: () -> Unit
) {
    private var removed = false

    @Synchronized
    fun remove() {
        if (removed) return
        removed = true
        onRemove()
    }
}

/**
 * Middleware registry — asal PluginManager ke `_middleware`
 * store + `has_middleware` + warn-once failure reporter ka roop.
 *
 * Har kind ki list darj ke kram me rehti hai — request chain me
 * wahi kram chalta hai, execution chain me pehle darj sabse
 * bahar wala frame banta hai (asal kram hu-ba-hu).
 */
class MiddlewareRegistry {
    private val lock = Any()
    private val llmRequestCallbacks = mutableListOf<NamedCallback<LlmRequestMiddleware>>()
    private val llmExecutionCallbacks = mutableListOf<NamedCallback<LlmExecutionMiddleware>>()
    private val toolRequestCallbacks = mutableListOf<NamedCallback<ToolRequestMiddleware>>()
    private val toolExecutionCallbacks = mutableListOf<NamedCallback<ToolExecutionMiddleware>>()

    /** Warn-once report ki chabiyaan (asal `_hook_failures_reported`). */
    private val reportedFailures = HashSet<String>()

    internal data class NamedCallback<C>(val name: String, val callback: C)

    private fun defaultName(callback: Any): String =
        callback::class.simpleName?.takeIf { it.isNotBlank() } ?: "middleware"

    fun registerLlmRequest(
        callback: LlmRequestMiddleware,
        name: String? = null
    ): MiddlewareRegistration {
        val entry = NamedCallback(name ?: defaultName(callback), callback)
        synchronized(lock) { llmRequestCallbacks.add(entry) }
        return MiddlewareRegistration {
            synchronized(lock) { llmRequestCallbacks.remove(entry) }
        }
    }

    fun registerLlmExecution(
        callback: LlmExecutionMiddleware,
        name: String? = null
    ): MiddlewareRegistration {
        val entry = NamedCallback(name ?: defaultName(callback), callback)
        synchronized(lock) { llmExecutionCallbacks.add(entry) }
        return MiddlewareRegistration {
            synchronized(lock) { llmExecutionCallbacks.remove(entry) }
        }
    }

    fun registerToolRequest(
        callback: ToolRequestMiddleware,
        name: String? = null
    ): MiddlewareRegistration {
        val entry = NamedCallback(name ?: defaultName(callback), callback)
        synchronized(lock) { toolRequestCallbacks.add(entry) }
        return MiddlewareRegistration {
            synchronized(lock) { toolRequestCallbacks.remove(entry) }
        }
    }

    fun registerToolExecution(
        callback: ToolExecutionMiddleware,
        name: String? = null
    ): MiddlewareRegistration {
        val entry = NamedCallback(name ?: defaultName(callback), callback)
        synchronized(lock) { toolExecutionCallbacks.add(entry) }
        return MiddlewareRegistration {
            synchronized(lock) { toolExecutionCallbacks.remove(entry) }
        }
    }

    /** Asal `has_middleware` — is kind par kuch darj hai ya nahi. */
    fun hasMiddleware(kind: String): Boolean = synchronized(lock) {
        when (kind) {
            MiddlewareKinds.LLM_REQUEST -> llmRequestCallbacks.isNotEmpty()
            MiddlewareKinds.LLM_EXECUTION -> llmExecutionCallbacks.isNotEmpty()
            MiddlewareKinds.TOOL_REQUEST -> toolRequestCallbacks.isNotEmpty()
            MiddlewareKinds.TOOL_EXECUTION -> toolExecutionCallbacks.isNotEmpty()
            else -> false
        }
    }

    internal fun llmRequestEntries(): List<NamedCallback<LlmRequestMiddleware>> =
        synchronized(lock) { llmRequestCallbacks.toList() }

    internal fun llmExecutionEntries(): List<NamedCallback<LlmExecutionMiddleware>> =
        synchronized(lock) { llmExecutionCallbacks.toList() }

    internal fun toolRequestEntries(): List<NamedCallback<ToolRequestMiddleware>> =
        synchronized(lock) { toolRequestCallbacks.toList() }

    internal fun toolExecutionEntries(): List<NamedCallback<ToolExecutionMiddleware>> =
        synchronized(lock) { toolExecutionCallbacks.toList() }

    /**
     * Warn-once failure report — asal `_report_hook_failure`
     * (surface "Middleware"): ek hi (kind, callback, galti-kism,
     * sandesh ke pehle 200 akshar) par pehli baar WARNING, uske
     * baad DEBUG — kharaab callback har call par ek jaisi galti
     * deta hai, log bharna nahi chahiye (#111922 wali seekh).
     */
    internal fun reportHookFailure(
        kind: String,
        callbackName: String,
        context: MiddlewareContext?,
        error: Throwable,
        surface: String = "Middleware"
    ) {
        val key = listOf(
            kind,
            callbackName,
            error::class.simpleName ?: "",
            (error.message ?: "").take(200)
        ).joinToString("|")
        val first = synchronized(lock) { reportedFailures.add(key) }
        if (first) {
            val provides = context?.observerPayload()?.keys
                ?.sorted()?.joinToString(", ")?.takeIf { it.isNotEmpty() } ?: "no fields"
            Log.w(
                TAG,
                "$surface '$kind' callback $callbackName raised: ${error.message} " +
                    "(${surface.lowercase()} provides: $provides; identical failures " +
                    "are logged at DEBUG from now on)"
            )
        } else {
            Log.d(TAG, "$surface '$kind' callback $callbackName raised again: ${error.message}")
        }
    }

    private companion object {
        const val TAG = "HermesMiddleware"
    }
}

/** Trace entry — asal niyam: source/reason/name me se jo khaali-na-ho strings hain wahi; kuch na ho toh `{"source": "plugin"}`. */
private fun <T> traceEntryOf(rewrite: MiddlewareRewrite<T>): Map<String, String> {
    val entry = LinkedHashMap<String, String>()
    rewrite.source?.takeIf { it.isNotBlank() }?.let { entry["source"] = it }
    rewrite.reason?.takeIf { it.isNotBlank() }?.let { entry["reason"] = it }
    rewrite.name?.takeIf { it.isNotBlank() }?.let { entry["name"] = it }
    return if (entry.isEmpty()) mapOf("source" to "plugin") else entry
}

/**
 * Request chain ka saajha andar wala hissa — asal
 * `_apply_request_chain` + `invoke_middleware` ka mila hua roop:
 * har callback ko abhi ka payload + asal payload milta hai; ek
 * ki galti report hokar chain aage badhti hai (callback isolation);
 * qabool rewrite agle callback ka payload ban jata hai aur ek
 * trace entry deta hai.
 */
private fun <T, C> applyRequestChain(
    registry: MiddlewareRegistry,
    kind: String,
    entries: List<MiddlewareRegistry.NamedCallback<C>>,
    payload: T,
    context: MiddlewareContext,
    invoke: (C, T, T) -> MiddlewareRewrite<T>?
): RequestMiddlewareResult<T> {
    if (entries.isEmpty()) {
        return RequestMiddlewareResult(payload = payload, originalPayload = payload)
    }
    val original = payload
    var current = payload
    val trace = mutableListOf<Map<String, String>>()
    for (entry in entries) {
        val outcome = try {
            invoke(entry.callback, current, original)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            registry.reportHookFailure(kind, entry.name, context, e)
            continue
        }
        if (outcome == null) continue
        current = outcome.payload
        trace += traceEntryOf(outcome)
    }
    return RequestMiddlewareResult(
        payload = current,
        originalPayload = original,
        changed = trace.isNotEmpty(),
        trace = trace
    )
}

/**
 * LLM request middleware lagao — asal `apply_llm_request_middleware`.
 * Kuch darj na ho toh payload jaisa ka waisa (asal `has_middleware`
 * gate wala raasta — [RequestMiddlewareResult.changed] jhooth,
 * trace khaali).
 */
fun applyLlmRequestMiddleware(
    registry: MiddlewareRegistry,
    request: ChatCompletionRequest,
    context: MiddlewareContext
): RequestMiddlewareResult<ChatCompletionRequest> =
    applyRequestChain(
        registry = registry,
        kind = MiddlewareKinds.LLM_REQUEST,
        entries = registry.llmRequestEntries(),
        payload = request,
        context = context
    ) { callback, current, original ->
        callback.apply(LlmRequestCall(current, original, context))
    }

/**
 * Tool request middleware lagao — asal
 * `apply_tool_request_middleware` (relay wala pehla charan is
 * app me nahi hai — upar KDoc dekho). Badle hue args hi aage
 * hooks/guardrails/approvals/execution ko dikhte hain.
 */
fun applyToolRequestMiddleware(
    registry: MiddlewareRegistry,
    toolName: String,
    args: JsonObject,
    context: MiddlewareContext
): RequestMiddlewareResult<JsonObject> =
    applyRequestChain(
        registry = registry,
        kind = MiddlewareKinds.TOOL_REQUEST,
        entries = registry.toolRequestEntries(),
        payload = args,
        context = context
    ) { callback, current, original ->
        callback.apply(ToolRequestCall(toolName, current, original, context))
    }

/**
 * Neeche wali parat se aayi galti ka nishan — asal
 * `_DownstreamExecutionError`: frame ki apni skip-and-continue
 * soch downstream ki galti ko kabhi nahi nigalti; frame ke
 * kinaare par nishan khul karke asal galti hi aage uthti hai.
 */
private class DownstreamExecutionError(val original: Throwable) : Exception(original)

/**
 * Execution chain ka ek frame — asal `_run_execution_chain` ke
 * `call_at` ka hu-ba-hu roop (neeche wali tafseel Middleware.kt
 * ki sar-KDoc me hai).
 */
private suspend fun <P, R> executionFrame(
    registry: MiddlewareRegistry,
    kind: String,
    entries: List<MiddlewareRegistry.NamedCallback<suspend (P, suspend (P) -> R) -> R>>,
    index: Int,
    payload: P,
    context: MiddlewareContext,
    terminal: suspend (P) -> R
): R {
    if (index >= entries.size) return terminal(payload)
    val entry = entries[index]
    var nextCalled = false
    var nextSucceeded = false
    var nextResult: R? = null
    val next: suspend (P) -> R = { nextPayload ->
        // Single-use: dusri baar downstream dobara chalega — yeh
        // retry nahi, contract violation hai (asal sandesh).
        if (nextCalled) {
            throw IllegalStateException(
                "Middleware '$kind' callback ${entry.name} called " +
                    "nextCall() more than once; downstream execution is single-use"
            )
        }
        nextCalled = true
        try {
            val result = executionFrame(
                registry, kind, entries, index + 1, nextPayload, context, terminal
            )
            nextSucceeded = true
            nextResult = result
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw DownstreamExecutionError(e)
        }
    }
    try {
        return entry.callback(payload, next)
    } catch (e: DownstreamExecutionError) {
        throw e.original
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // Frame ki APNI galti: warn-once report, phir — next safal
        // ho chuka ho toh wahi natija; next bula ho par safal na
        // hua ho toh galti aage; warna is frame ko skip karke
        // chain aage (asal skip-and-continue).
        registry.reportHookFailure(kind, entry.name, context, e)
        if (nextSucceeded) {
            @Suppress("UNCHECKED_CAST")
            return nextResult as R
        }
        if (nextCalled) throw e
        return executionFrame(
            registry, kind, entries, index + 1, payload, context, terminal
        )
    }
}

/**
 * LLM execution middleware ki chain chalao — asal
 * `run_llm_execution_middleware`. Kuch darj na ho toh [terminal]
 * seedha chalta hai (asal: callbacks khaali hon toh
 * `terminal_call(payload)`).
 */
suspend fun runLlmExecutionMiddleware(
    registry: MiddlewareRegistry,
    request: ChatCompletionRequest,
    originalRequest: ChatCompletionRequest,
    context: MiddlewareContext,
    terminal: suspend (ChatCompletionRequest) -> ChatCompletionResponse
): ChatCompletionResponse {
    val raw = registry.llmExecutionEntries()
    if (raw.isEmpty()) return terminal(request)
    val entries = raw.map { entry ->
        MiddlewareRegistry.NamedCallback<suspend (ChatCompletionRequest, suspend (ChatCompletionRequest) -> ChatCompletionResponse) -> ChatCompletionResponse>(
            entry.name
        ) { payload, next ->
            entry.callback.execute(LlmExecutionCall(payload, originalRequest, context, next))
        }
    }
    return executionFrame(
        registry, MiddlewareKinds.LLM_EXECUTION, entries, 0, request, context, terminal
    )
}

/**
 * Tool execution middleware ki chain chalao — asal
 * `run_tool_execution_middleware`. Kuch darj na ho toh
 * [terminal] seedha chalta hai.
 */
suspend fun runToolExecutionMiddleware(
    registry: MiddlewareRegistry,
    toolName: String,
    args: JsonObject,
    originalArgs: JsonObject,
    context: MiddlewareContext,
    terminal: suspend (JsonObject) -> String
): String {
    val raw = registry.toolExecutionEntries()
    if (raw.isEmpty()) return terminal(args)
    val entries = raw.map { entry ->
        MiddlewareRegistry.NamedCallback<suspend (JsonObject, suspend (JsonObject) -> String) -> String>(
            entry.name
        ) { payload, next ->
            entry.callback.execute(ToolExecutionCall(toolName, payload, originalArgs, context, next))
        }
    }
    return executionFrame(
        registry, MiddlewareKinds.TOOL_EXECUTION, entries, 0, args, context, terminal
    )
}
