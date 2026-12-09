package com.hermes.agent.agent

import android.util.Log
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Hook bus — asal `hermes_cli/plugins.py` ka `PluginManager.invoke_hook`
 * + `hermes_cli/lifecycle.py` ka dispatch, Kotlin roop.
 *
 * Asal me plugin `register(ctx)` se `VALID_HOOKS` par callbacks darj karte
 * hain aur har `invoke_hook()` site unhe bulati hai. Yaha wahi bus hai —
 * callbacks Kotlin code hain (`HookCallback`), koi Python plugin nahi.
 * Shell-script wale hooks is bus par NAHI chalte (Android par shell hi
 * nahi hai) — unka config model + jawab-parse `ShellHooks.kt` me hai.
 *
 * Dispatch niyam (asal jaisa):
 * - Registration order me bulaya jata hai; har callback alag-thalag hai —
 *   ek ki gadbad (exception) sirf log hoti hai, baaki chalte hain.
 * - Sirf non-null natije wapas aate hain (asal `invoke_hook` jaisa).
 * - Timeout wale events ([TIMEOUT_BOUNDED_HOOKS] + `pre_tool_call`) har
 *   callback ko daemon worker par chalate hain, `plugins.
 *   hook_callback_timeout` (default 30s, max 600s) ki seema ke saath;
 *   timeout par worker ko chhoda jata hai (join kabhi nahi — asal #6622
 *   wala hang), wahi callback 60s tak dabaa rehta hai, aur ek callback
 *   ke zyada se zyada 3 latke hue workers ho sakte hain.
 * - `pre_tool_call` fail-closed hai: timeout ya exception par block
 *   directive milti hai; baaki bounded hooks fail-open (skip).
 * - `subagent_stop` hamesha caller thread par chalta hai (asal
 *   `_HOOK_CALLER_THREAD_HOOKS`).
 */
object HookConstants {
    /** Asal `plugins_dispatch._HOOK_CALLBACK_TIMEOUT_SECS`. */
    const val DEFAULT_CALLBACK_TIMEOUT_SECONDS = 30.0

    /** Asal `plugins_dispatch._MAX_HOOK_CALLBACK_TIMEOUT_SECS`. */
    const val MAX_CALLBACK_TIMEOUT_SECONDS = 600.0

    /** Asal `_HOOK_TIMEOUT_SUPPRESSION_SECONDS` — timeout ke baad dabao. */
    const val TIMEOUT_SUPPRESSION_SECONDS = 60.0

    /** Asal `_HOOK_MAX_ABANDONED_WORKERS` — ek callback ke latke workers. */
    const val MAX_ABANDONED_WORKERS = 3

    /** Asal `_PRE_TOOL_CALL_TIMEOUT_BLOCK_MESSAGE`. */
    const val PRE_TOOL_CALL_TIMEOUT_BLOCK_MESSAGE =
        "pre_tool_call plugin callback timed out or is still running"

    /** Asal `plugins_dispatch._HOOK_TIMEOUT_BOUNDED_HOOKS`. */
    val TIMEOUT_BOUNDED_HOOKS: Set<String> = setOf(
        "post_tool_call", "transform_terminal_output", "transform_tool_result",
        "transform_llm_output", "pre_llm_call", "post_llm_call",
        "pre_api_request", "post_api_request", "api_request_error",
        "pre_auxiliary_call", "post_auxiliary_call",
        "pre_verify", "on_session_start", "on_session_end",
        "post_gateway_admission"
    )

    /** Asal `plugins_dispatch._HOOK_TIMEOUT_FAIL_CLOSED_HOOKS`. */
    val TIMEOUT_FAIL_CLOSED_HOOKS: Set<String> = setOf("pre_tool_call")

    /** Asal `plugins_dispatch._HOOK_CALLER_THREAD_HOOKS`. */
    val CALLER_THREAD_HOOKS: Set<String> = setOf("subagent_stop")
}

/** Ek hook callback — asal plugin ka `register(ctx)` se darj function. */
fun interface HookCallback {
    fun onHook(event: String, payload: JsonObject): JsonElement?
}

/**
 * `pre_tool_call` ka suljha hua nirdesh — asal
 * `plugins._PreToolCallDirective` ka roop: `block` > `approve` > kuch
 * nahi (asal #87420 wali precedence, registration order nahi).
 */
data class PreToolCallDirective(
    /** "block" | "approve" | null (aage badho). */
    val action: String? = null,
    val message: String? = null,
    val ruleKey: String? = null,
    /** `modify` nirdeshon se joda hua args (shallow merge, asal jaisa). */
    val modifiedArgs: JsonObject? = null
)

/**
 * Hook bus — asal `PluginManager._hooks` dict + `invoke_hook` ka roop.
 *
 * [hookCallbackTimeoutSeconds] asal `plugins.hook_callback_timeout` hai
 * (<= 0 = bounded path band, callbacks seedha caller thread par).
 */
class HookBus(
    private val hookCallbackTimeoutSeconds: Double = HookConstants.DEFAULT_CALLBACK_TIMEOUT_SECONDS
) {
    private val timeoutSeconds: Double =
        hookCallbackTimeoutSeconds.coerceIn(0.0, HookConstants.MAX_CALLBACK_TIMEOUT_SECONDS)

    private val lock = Any()

    /** Event -> registration order wali callbacks. */
    private val callbacks: MutableMap<String, MutableList<HookCallback>> = LinkedHashMap()

    /** (event, callback identity) -> suppression khatm hone ka waqt (ms). */
    private val suppressedUntil: MutableMap<Pair<String, Int>, Long> = mutableMapOf()

    /** (event, callback identity) -> latke hue worker threads. */
    private val abandoned: MutableMap<Pair<String, Int>, MutableSet<Thread>> = mutableMapOf()

    /** Chal rahe bounded calls: (event, callback identity, call id). */
    private val running: MutableSet<Triple<String, Int, String>> = mutableSetOf()

    /**
     * Callback darj karo (asal `PluginContext.register_hook`).
     * Naam na ho toh false — asal VALID_HOOKS ki list hi chalti hai.
     */
    fun register(event: String, callback: HookCallback): Boolean {
        if (event !in OutboundWebhookConstants.VALID_HOOKS) {
            Log.w(TAG, "unknown hook event '$event' — not registered (valid: ${OutboundWebhookConstants.VALID_HOOKS.sorted().joinToString(", ")})")
            return false
        }
        synchronized(lock) {
            callbacks.getOrPut(event) { mutableListOf() }.add(callback)
        }
        return true
    }

    /** Callback hatao; true = mila aur hata. */
    fun unregister(event: String, callback: HookCallback): Boolean = synchronized(lock) {
        callbacks[event]?.remove(callback) ?: false
    }

    /** Asal `has_hook` — is event par koi callback hai ya nahi. */
    fun hasHook(event: String): Boolean = synchronized(lock) {
        callbacks[event]?.isNotEmpty() == true
    }

    /** Test-only helper — registry + timeout bookkeeping saaf karo. */
    fun resetForTests() {
        synchronized(lock) {
            callbacks.clear()
            suppressedUntil.clear()
            abandoned.clear()
            running.clear()
        }
    }

    /**
     * Asal `invoke_hook` — saare callbacks registration order me; sirf
     * non-null natije wapas. Kabhi throw nahi karta (callback ki gadbad
     * log hokar skip hoti hai; `pre_tool_call` par fail-closed block).
     */
    fun invokeHook(event: String, kwargs: Map<String, JsonElement?> = emptyMap()): List<JsonElement> {
        val snapshot = synchronized(lock) { callbacks[event]?.toList().orEmpty() }
        if (snapshot.isEmpty()) return emptyList()
        val payload = buildPayload(event, kwargs)
        val callId = callIdentity(kwargs)
        val results = mutableListOf<JsonElement>()
        val failClosed = event in HookConstants.TIMEOUT_FAIL_CLOSED_HOOKS
        for (cb in snapshot) {
            val ret = try {
                invokeOne(event, cb, payload, callId)
            } catch (e: Exception) {
                Log.w(TAG, "hook '$event' callback ${callbackName(cb)} raised: ${e.message}")
                if (failClosed) {
                    results.add(failClosedBlock(event, cb, e))
                }
                continue
            }
            if (ret === HOOK_SKIPPED) {
                if (failClosed) {
                    results.add(
                        buildJsonObject {
                            put("action", JsonPrimitive("block"))
                            put("message", JsonPrimitive(HookConstants.PRE_TOOL_CALL_TIMEOUT_BLOCK_MESSAGE))
                        }
                    )
                }
                continue
            }
            if (ret != null && ret !== HOOK_SKIPPED) results.add(ret as JsonElement)
        }
        return results
    }

    /**
     * Observer events ke liye fire-and-forget — asal `invoke_hook` ka
     * natija-chhodo wala istemal (post_tool_call / post_api_request /
     * on_session_start jaisi jagahen). Daemon thread par chalta hai,
     * turn ko kabhi block nahi karta, kabhi throw nahi karta.
     */
    fun fire(event: String, kwargs: Map<String, JsonElement?> = emptyMap()) {
        if (!hasHook(event)) return
        val thread = Thread(
            {
                try {
                    invokeHook(event, kwargs)
                } catch (e: Exception) {
                    Log.w(TAG, "hook fire '$event' failed: ${e.message}")
                }
            },
            "hookbus-$event"
        )
        thread.isDaemon = true
        thread.start()
    }

    /**
     * `pre_tool_call` nirdesh suljhao — asal
     * `plugins._get_pre_tool_call_directive_details` ka poora port:
     * `block` > `approve` > kuch nahi; `modify` shallow-merge hokar
     * jama hota hai (block aane par bhi ab tak ke modify dikhte hain);
     * pehla block turant jeetta hai; approve poori list scan hone
     * ke baad pehla valid wala.
     */
    fun resolvePreToolCall(
        toolName: String,
        args: JsonObject,
        kwargs: Map<String, JsonElement?> = emptyMap()
    ): PreToolCallDirective {
        val allKwargs = kwargs +
            mapOf("tool_name" to JsonPrimitive(toolName), "args" to args)
        val results = invokeHook("pre_tool_call", allKwargs)
        var modified: JsonObject? = null
        var firstApprove: Pair<String?, String?>? = null
        for (result in results) {
            val obj = result as? JsonObject ?: continue
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull
            if (action == "modify") {
                val partial = obj["args"] as? JsonObject
                if (partial != null && partial.isNotEmpty()) {
                    val base = modified ?: args
                    modified = JsonObject(base.toMap() + partial.toMap())
                }
                continue
            }
            if (action != "block" && action != "approve") continue
            val message = (obj["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            // Block nirdesh ko message chahiye (woh tool result banta hai).
            if (action == "block" && message == null) continue
            if (action == "block") {
                return PreToolCallDirective(action = "block", message = message, modifiedArgs = modified)
            }
            if (firstApprove == null) {
                val ruleKey = (obj["rule_key"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
                firstApprove = message to ruleKey
            }
        }
        if (firstApprove != null) {
            return PreToolCallDirective(
                action = "approve",
                message = firstApprove.first,
                ruleKey = firstApprove.second,
                modifiedArgs = modified
            )
        }
        return PreToolCallDirective(modifiedArgs = modified)
    }

    /**
     * `transform_tool_result` — asal `_apply_transform_tool_result_hook`:
     * pehla string natija jeetta hai, baaki ignore.
     */
    fun transformToolResult(results: List<JsonElement>): String? {
        for (result in results) {
            val text = (result as? JsonPrimitive)?.contentOrNull
            if (text != null) return text
        }
        return null
    }

    /**
     * `pre_verify` continue-message — asal `_parse_pre_verify` ka
     * natija roop: action `continue`/`block` + khaali-na message.
     */
    fun preVerifyContinueMessage(results: List<JsonElement>): String? {
        for (result in results) {
            val obj = result as? JsonObject ?: continue
            val action = (obj["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            val message = (obj["message"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["reason"] as? JsonPrimitive)?.contentOrNull
            if (action in setOf("continue", "block") && !message.isNullOrBlank()) {
                return message.trim()
            }
        }
        return null
    }

    /**
     * `on_session_finalize` ke user-facing sandesh — asal
     * `lifecycle.session_end_messages`: khaali-na string, ya
     * `{"message": str}`.
     */
    fun sessionEndMessages(results: List<JsonElement>): List<String> {
        val out = mutableListOf<String>()
        for (result in results) {
            val text = when (result) {
                is JsonPrimitive -> result.contentOrNull
                is JsonObject -> (result["message"] as? JsonPrimitive)?.contentOrNull
                else -> null
            }
            if (!text.isNullOrBlank()) out.add(text.trim())
        }
        return out
    }

    /**
     * Bus ko `PreVerifyGate` se jodo — asal
     * `get_pre_verify_continue_message` ka Kotlin saathi: `pre_verify`
     * callbacks se pehla continue-message; na ho toh null.
     */
    fun asPreVerifyHook(): PreVerifyHook = PreVerifyHook { context ->
        val kwargs = mapOf<String, JsonElement?>(
            "session_id" to JsonPrimitive(context.sessionId),
            "platform" to JsonPrimitive(context.platform),
            "model" to JsonPrimitive(context.model),
            "coding" to JsonPrimitive(context.coding),
            "attempt" to JsonPrimitive(context.attempt),
            "final_response" to JsonPrimitive(context.finalResponse),
            "changed_paths" to buildJsonObject {
                put("paths", JsonPrimitive(context.changedPaths.joinToString(",")))
            }
        )
        preVerifyContinueMessage(invokeHook("pre_verify", kwargs))
    }

    private fun buildPayload(event: String, kwargs: Map<String, JsonElement?>): JsonObject {
        return buildJsonObject {
            put("hook_event_name", JsonPrimitive(event))
            for ((k, v) in kwargs) put(k, v ?: JsonNull)
        }
    }

    /** Asal `_hook_call_identity` jaisa — samvarti calls ko alag pehchan. */
    private fun callIdentity(kwargs: Map<String, JsonElement?>): String {
        val session = (kwargs["session_id"] as? JsonPrimitive)?.contentOrNull ?: ""
        val toolCall = (kwargs["tool_call_id"] as? JsonPrimitive)?.contentOrNull ?: ""
        val turn = (kwargs["turn_id"] as? JsonPrimitive)?.contentOrNull ?: ""
        return "$session|$toolCall|$turn"
    }

    private fun callbackName(cb: HookCallback): String = cb.toString().take(120)

    private fun failClosedBlock(event: String, cb: HookCallback, exc: Exception): JsonObject {
        return buildJsonObject {
            put("action", JsonPrimitive("block"))
            put(
                "message",
                JsonPrimitive(
                    "$event plugin callback ${callbackName(cb)} raised " +
                        "${exc::class.simpleName ?: "Exception"}: ${(exc.message ?: "").take(200)}"
                )
            )
        }
    }

    /**
     * Ek callback chalao — timeout wale events par daemon worker +
     * seema (asal `_run_hook_callback_bounded`); baaki seedha caller
     * thread par. [HOOK_SKIPPED] = dabaa hua / abhi chal raha / cap
     * paar / timeout (worker chhoda gaya, join nahi).
     */
    private fun invokeOne(event: String, cb: HookCallback, payload: JsonObject, callId: String): Any? {
        val bounded = event in HookConstants.TIMEOUT_BOUNDED_HOOKS ||
            event in HookConstants.TIMEOUT_FAIL_CLOSED_HOOKS
        if (!bounded || timeoutSeconds <= 0.0 || event in HookConstants.CALLER_THREAD_HOOKS) {
            return cb.onHook(event, payload)
        }
        val key = event to System.identityHashCode(cb)
        val gateKey = Triple(event, System.identityHashCode(cb), callId)
        synchronized(lock) {
            val suppressed = suppressedUntil[key]
            if (gateKey in running ||
                (suppressed != null && suppressed > System.currentTimeMillis())
            ) {
                Log.w(TAG, "hook '$event' callback ${callbackName(cb)} skipped after previous timeout or while still running")
                return HOOK_SKIPPED
            }
            val abandonedSet = abandoned[key]
            if (abandonedSet != null && abandonedSet.size >= HookConstants.MAX_ABANDONED_WORKERS) {
                Log.w(TAG, "hook '$event' callback ${callbackName(cb)} skipped — too many abandoned workers")
                return HOOK_SKIPPED
            }
            running.add(gateKey)
        }
        val task = FutureTask<JsonElement?> { cb.onHook(event, payload) }
        val worker = Thread(task, "hookbus-worker-$event")
        worker.isDaemon = true
        try {
            worker.start()
            val result = task.get((timeoutSeconds * 1000).toLong(), TimeUnit.MILLISECONDS)
            synchronized(lock) { running.remove(gateKey) }
            return result
        } catch (e: TimeoutException) {
            // Worker chhoda gaya, join kabhi nahi (asal #6622 wala hang).
            synchronized(lock) {
                running.remove(gateKey)
                abandoned.getOrPut(key) { mutableSetOf() }.add(worker)
                suppressedUntil[key] =
                    System.currentTimeMillis() + (HookConstants.TIMEOUT_SUPPRESSION_SECONDS * 1000).toLong()
            }
            Log.w(TAG, "hook '$event' callback ${callbackName(cb)} timed out after ${timeoutSeconds}s")
            return HOOK_SKIPPED
        } catch (e: Exception) {
            synchronized(lock) { running.remove(gateKey) }
            throw e
        }
    }

    companion object {
        private const val TAG = "HookBus"

        /** Bounded run ka skip nishan (asal `_HOOK_SKIPPED`). */
        private val HOOK_SKIPPED: Any = Any()
    }
}
