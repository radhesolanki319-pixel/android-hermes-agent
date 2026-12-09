package com.hermes.agent.agent

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Outbound webhooks — asal `agent/outbound_webhooks.py` ka poora port.
 *
 * `hooks.outbound` wali config entries (url, events, secret_env/secret, matcher,
 * timeout, name) ko plugin hook manager ki jagah yahi class darj karti hai: har
 * `fire()` site (turn loop ke andar) se lifecycle event aate hain aur yeh class
 * unhe fire-and-forget tareeke se bahar POST karti hai — bounded queue (256) +
 * ek background worker, taaki koi target kabhi tool call ya agent flow ko rok
 * na sake. Secret hone par HMAC-SHA256 se sign hota hai
 * (`X-Hermes-Signature-256: sha256=<hex>`, raw body par).
 *
 * Asal se farq (jaanta-boojh kar, KDoc me likha hai):
 * - Asal callbacks `PluginManager._hooks` dict par darj hote hain aur har
 *   `invoke_hook()` site se chalte hain; yaha koi plugin hook manager abhi
 *   nahi hai (§8 hooks system alag hissa hai), isliye yeh class apni
 *   registry rakhti hai aur turn loop seedha `fire()` bulata hai.
 * - `HERMES_SAFE_MODE=1` wala skip nahi hai — Android process ke env ko
 *   user badal nahi sakta; band karna ho toh `hooks.outbound` khaali rakho.
 * - `secret_env` asal me profile secret scope (`.env`) se aata hai; yaha
 *   [secretResolver] se aata hai (HermesApp `ProviderKeyStore.getApiKey`
 *   deta hai — Keystore-encrypted, kabhi plaintext config me nahi).
 * - Payload ka `cwd` asal me process CWD hota hai; Android par koi CWD
 *   nahi hota, isliye home dir ([homeDir]) ka path jata hai.
 * - `profile` fire ke waqt [profileName] se aata hai (asal multiplex
 *   wala niyam — fire karne wala profile hi pehchan batata hai).
 * - Redirects nahi follow hote (asal `_NoRedirectHandler` jaisa): 3xx
 *   final hai, kyunki redirect POST ko body-less GET bana deta.
 */
object OutboundWebhookConstants {
    const val DEFAULT_TIMEOUT_SECONDS = 10
    const val MAX_TIMEOUT_SECONDS = 60
    const val MAX_DELIVERY_ATTEMPTS = 2
    const val RETRY_BACKOFF_SECONDS = 1.0
    const val QUEUE_MAX_SIZE = 256
    const val USER_AGENT = "Hermes-Agent-Outbound-Webhook"
    const val SIGNATURE_HEADER = "X-Hermes-Signature-256"
    const val EVENT_HEADER = "X-Hermes-Event"
    const val DELIVERY_HEADER = "X-Hermes-Delivery"

    /** Asal `hermes_cli/plugins.py` ka `VALID_HOOKS` — poora set, jaisa hai waisa. */
    val VALID_HOOKS: Set<String> = setOf(
        "pre_tool_call", "post_tool_call", "transform_terminal_output", "transform_tool_result",
        "transform_llm_output", "pre_llm_call", "post_llm_call",
        "on_stream_start", "on_stream_delta", "on_stream_end", "on_interim_message",
        "pre_verify", "pre_api_request", "post_api_request", "api_request_error",
        "pre_auxiliary_call", "post_auxiliary_call",
        "transform_api_error_classification", "on_session_start", "on_session_end",
        "on_session_finalize", "on_session_reset",
        "on_skill_lifecycle", "subagent_start", "subagent_stop",
        "pre_gateway_dispatch", "post_gateway_admission",
        "agent_loop_stopped",
        "pre_approval_request", "post_approval_response",
        "on_human_input_request", "on_human_input_resolved",
        "on_room_member_activity",
        "pre_transcription",
        "kanban_task_claimed", "kanban_task_completed", "kanban_task_blocked",
        "on_kanban_worker_spawned", "on_kanban_worker_exited", "on_kanban_worker_stale_claim",
        "on_kanban_task_updated", "on_kanban_dispatch_tick",
        "gateway_platform_event",
        "pre_command"
    )

    /** Sirf in events par `matcher` mana jata hai (asal `_TOOL_EVENTS`). */
    val TOOL_EVENTS: Set<String> = setOf("pre_tool_call", "post_tool_call")
}

/**
 * `hooks.outbound` ki ek entry ka parse kiya hua roop (asal `WebhookTarget`).
 *
 * `matcher` sirf tool events par chalta hai; galat regex hone par literal
 * equality fallback hai (asal `_ToolMatcherMixin` jaisa — regex compile
 * fail ho toh `compiledMatcher` null rehta hai aur naam barabar hona
 * chahiye).
 */
data class WebhookTarget(
    val url: String,
    val events: List<String>,
    val name: String = "",
    val secret: String? = null,
    val matcher: String? = null,
    val timeout: Int = OutboundWebhookConstants.DEFAULT_TIMEOUT_SECONDS
) {
    val label: String get() = name.ifEmpty { url }

    /** Compile kiya hua matcher — galat regex par null (literal fallback). */
    val compiledMatcher: Regex? = try {
        matcher?.let { Regex(it) }
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Asal `matches_tool` — matcher na ho toh sab match; regex `fullmatch` jaisa. */
    fun matchesTool(toolName: String?): Boolean {
        if (matcher.isNullOrEmpty()) return true
        if (toolName == null) return false
        val compiled = compiledMatcher
        if (compiled == null) return toolName == matcher
        return compiled.matchEntire(toolName) != null
    }
}

/** Ek queued delivery — asal `_build_delivery` ka dict roop. */
data class WebhookDelivery(
    val url: String,
    val label: String,
    val event: String,
    val body: ByteArray,
    val headers: Map<String, String>,
    val timeout: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WebhookDelivery) return false
        return url == other.url && label == other.label && event == other.event &&
            body.contentEquals(other.body) && headers == other.headers && timeout == other.timeout
    }

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + event.hashCode()
        result = 31 * result + body.contentHashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + timeout
        return result
    }
}

/**
 * Outbound webhook dispatcher — asal `agent/outbound_webhooks.py` ke
 * `register_from_config` / `fire` / `flush` / `re_register_config_hooks`
 * ka Kotlin roop.
 *
 * [homeDir] idempotence key ka hissa hai (asal `_home_key` — multiplex
 * profile ka apna home); [profileName] har fire par padha jata hai;
 * [secretResolver] `secret_env` naam se secret lata hai (na mile toh
 * delivery unsigned jati hai, asal warning jaisa).
 *
 * [transport] test ke liye inject kiya ja sakta hai: URL + delivery lekar
 * HTTP status code deta hai, transport fail par null. Default OkHttp
 * (redirects band) se POST karta hai.
 */
class OutboundWebhooks(
    private val homeDir: File,
    private val profileName: () -> String = { "default" },
    private val secretResolver: (String) -> String? = { null },
    private val transport: (WebhookDelivery) -> Int? = { delivery -> defaultTransport(delivery) },
    private val now: () -> Instant = { Instant.now() },
    private val newDeliveryId: () -> String = { UUID.randomUUID().toString().replace("-", "") }
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = true
    }

    private val homeKey: String = try {
        homeDir.canonicalPath
    } catch (e: Exception) {
        homeDir.absolutePath
    }

    private val registeredLock = Any()

    /** (home, event, url) — asal `_registered` set (idempotence). */
    private val registered: MutableSet<Triple<String, String, String>> = mutableSetOf()

    /** Wired targets — asal manager ke `_hooks` dict ki jagah. */
    private val registeredTargets: MutableList<WebhookTarget> = mutableListOf()

    private val deliveryQueue = LinkedBlockingQueue<WebhookDelivery>(OutboundWebhookConstants.QUEUE_MAX_SIZE)
    private val inFlight = AtomicInteger(0)
    private val workerLock = Any()
    private var worker: Thread? = null

    /**
     * Config se saare outbound webhooks darj karo (asal `register_from_config`).
     * Kharab `hooks.outbound` par zero targets — kabhi throw nahi karta.
     * Dobara bulana idempotent hai (asal jaisa).
     */
    fun registerFromConfig(config: JsonObject?): List<WebhookTarget> {
        val targets = iterConfiguredTargets(config)
        if (targets.isEmpty()) return emptyList()
        val wired = mutableListOf<WebhookTarget>()
        synchronized(registeredLock) {
            for (target in targets) {
                var wiredAny = false
                for (event in target.events) {
                    val key = Triple(homeKey, event, target.url)
                    if (key in registered) continue
                    registered.add(key)
                    wiredAny = true
                    Log.i(TAG, "outbound webhook registered: $event -> ${target.label} (matcher=${target.matcher}, timeout=${target.timeout}s)")
                }
                if (wiredAny) {
                    registeredTargets.add(target)
                    wired.add(target)
                }
            }
        }
        return wired
    }

    /**
     * Bina darj kiye `hooks.outbound` parse karo (asal `iter_configured_targets` —
     * `hermes hooks list` ke liye).
     */
    fun iterConfiguredTargets(config: JsonObject?): List<WebhookTarget> {
        if (config == null) return emptyList()
        val hooksCfg = config["hooks"] as? JsonObject ?: return emptyList()
        val raw = hooksCfg["outbound"] ?: return emptyList()
        if (raw !is JsonArray) {
            Log.w(TAG, "hooks.outbound must be a list of webhook targets; got ${raw::class.simpleName}")
            return emptyList()
        }
        return raw.mapIndexedNotNull { index, entry -> parseSingleTarget(index, entry) }
    }

    /**
     * Ek event fire karo — notify-only, kabhi block nahi karta, kabhi throw
     * nahi karta (asal `_make_callback` jaisa). Har target ko apni
     * `delivery_id` milti hai; tool event par matcher check hota hai.
     */
    fun fire(event: String, kwargs: Map<String, JsonElement?> = emptyMap()) {
        val targets = synchronized(registeredLock) {
            registeredTargets.filter { event in it.events }
        }
        if (targets.isEmpty()) return
        for (target in targets) {
            if (event in OutboundWebhookConstants.TOOL_EVENTS) {
                val toolName = (kwargs["tool_name"] as? JsonPrimitive)?.contentOrNull
                if (!target.matchesTool(toolName)) continue
            }
            val deliveryId = newDeliveryId()
            val body = try {
                serializePayload(event, kwargs, deliveryId)
            } catch (e: Exception) {
                Log.w(TAG, "outbound webhook payload serialization failed (event=$event target=${target.label}): ${e.message}")
                continue
            }
            enqueue(buildDelivery(event, target, body, deliveryId))
        }
    }

    /**
     * Queue khaali hone tak ruko (asal `flush`, default 5s); true = drain hua.
     * Band hone par (app shutdown) bachi deliveries nikalne ke liye.
     */
    fun flush(timeoutSeconds: Double = 5.0): Boolean {
        val deadlineNanos = System.nanoTime() + (timeoutSeconds * 1_000_000_000L).toLong()
        while (System.nanoTime() < deadlineNanos) {
            if (deliveryQueue.isEmpty() && inFlight.get() == 0) return true
            try {
                Thread.sleep(20)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return deliveryQueue.isEmpty() && inFlight.get() == 0
    }

    /**
     * Is home ki registrations bhool kar config se dobara darj karo (asal
     * `re_register_config_hooks` — plugin force-reload ke baad).
     */
    fun reRegister(config: JsonObject?) {
        synchronized(registeredLock) {
            registered.removeAll { it.first == homeKey }
            registeredTargets.clear()
        }
        registerFromConfig(config)
    }

    /** Test-only helper (asal `reset_for_tests`) — registry + queue saaf karo. */
    fun resetForTests() {
        synchronized(registeredLock) {
            registered.clear()
            registeredTargets.clear()
        }
        while (true) {
            val d = deliveryQueue.poll() ?: break
            inFlight.decrementAndGet()
        }
    }

    /** Kitne targets is event par darj hain (fire-site ke `has_hook` jaisa). */
    fun hasTargets(event: String): Boolean = synchronized(registeredLock) {
        registeredTargets.any { event in it.events }
    }

    private fun parseSingleTarget(index: Int, raw: JsonElement): WebhookTarget? {
        fun warn(msg: String) = Log.w(TAG, "hooks.outbound[$index]$msg")
        val obj = raw as? JsonObject
        if (obj == null) {
            warn(" must be a mapping with 'url' and 'events' keys; got ${raw::class.simpleName}")
            return null
        }
        val urlRaw = (obj["url"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (urlRaw.isNullOrEmpty()) {
            warn(" is missing a non-empty 'url'")
            return null
        }
        val url = urlRaw
        if (!url.lowercase().startsWith("http://") && !url.lowercase().startsWith("https://")) {
            warn(".url must be http(s); got '$url' — skipped")
            return null
        }
        if (url.lowercase().startsWith("http://")) {
            warn(".url uses plain http:// — payloads (including tool inputs) travel unencrypted. Prefer https.")
        }
        val eventsRaw = obj["events"]
        val validList = OutboundWebhookConstants.VALID_HOOKS.sorted().joinToString(", ")
        if (eventsRaw !is JsonArray || eventsRaw.isEmpty()) {
            warn(" needs a non-empty 'events' list (valid: $validList)")
            return null
        }
        val events = mutableListOf<String>()
        for (evEl in eventsRaw) {
            val ev = (evEl as? JsonPrimitive)?.contentOrNull ?: continue
            if (ev in OutboundWebhookConstants.VALID_HOOKS) {
                events.add(ev)
            } else {
                warn(": unknown event '$ev' ignored (valid: $validList)")
            }
        }
        if (events.isEmpty()) {
            warn(" has no valid events — skipped")
            return null
        }
        var matcher = (obj["matcher"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
        if (matcher != null && !events.any { it in OutboundWebhookConstants.TOOL_EVENTS }) {
            warn(".matcher='$matcher' will be ignored — matcher is only honored for pre_tool_call / post_tool_call.")
            matcher = null
        }
        val timeoutRaw = obj["timeout"]
        var timeout = OutboundWebhookConstants.DEFAULT_TIMEOUT_SECONDS
        if (timeoutRaw != null) {
            val parsed = (timeoutRaw as? JsonPrimitive)?.content?.toIntOrNull()
            if (parsed == null) {
                warn(".timeout must be an int (got $timeoutRaw); using default ${OutboundWebhookConstants.DEFAULT_TIMEOUT_SECONDS}s")
            } else {
                timeout = parsed
            }
        }
        // `secret_env` (env var naam, pehle) `secret` se jeetta hai. Secret
        // sirf resolver se aata hai (Keystore) — config me kabhi nahi likha jata.
        val secretEnv = (obj["secret_env"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
        val secret: String? = if (secretEnv != null) {
            val resolved = secretResolver(secretEnv)?.takeIf { it.isNotEmpty() }
            if (resolved == null) {
                warn(".secret_env='$secretEnv' is not set — deliveries will be UNSIGNED")
            }
            resolved
        } else {
            (obj["secret"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
        }
        val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim() ?: ""
        return WebhookTarget(
            url = url, events = events, name = name, secret = secret,
            matcher = matcher,
            timeout = timeout.coerceIn(1, OutboundWebhookConstants.MAX_TIMEOUT_SECONDS)
        )
    }

    /**
     * POST body banao: shell-hooks stdin roop + delivery metadata (asal
     * `_serialize_payload`). Key order wire order hai: hook_event_name,
     * profile, tool_name, tool_input, session_id, cwd, extra, delivery_id,
     * timestamp. `delivery_id` aur `timestamp` HMAC-signed body ke andar
     * hain — replay protection bhi yahi hai.
     */
    fun serializePayload(event: String, kwargs: Map<String, JsonElement?>, deliveryId: String): ByteArray {
        val topLevelKeys = setOf("tool_name", "args", "session_id", "parent_session_id")
        val toolInput = kwargs["args"].let { if (it is JsonObject) it else JsonNull }
        val sessionId = (kwargs["session_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: (kwargs["parent_session_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: ""
        val extra = buildJsonObject {
            for ((k, v) in kwargs) {
                if (k !in topLevelKeys) put(k, v ?: JsonNull)
            }
        }
        val payload = buildJsonObject {
            put("hook_event_name", JsonPrimitive(event))
            put("profile", JsonPrimitive(profileName()))
            put("tool_name", kwargs["tool_name"] ?: JsonNull)
            put("tool_input", toolInput)
            put("session_id", JsonPrimitive(sessionId))
            put("cwd", JsonPrimitive(homeDir.absolutePath))
            put("extra", extra)
            put("delivery_id", JsonPrimitive(deliveryId))
            put("timestamp", JsonPrimitive(now().toString()))
        }
        return json.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8)
    }

    private fun buildDelivery(event: String, target: WebhookTarget, body: ByteArray, deliveryId: String): WebhookDelivery {
        val headers = mutableMapOf(
            "Content-Type" to "application/json",
            "User-Agent" to OutboundWebhookConstants.USER_AGENT,
            OutboundWebhookConstants.EVENT_HEADER to event,
            OutboundWebhookConstants.DELIVERY_HEADER to deliveryId
        )
        val secret = target.secret
        if (!secret.isNullOrEmpty()) {
            val digest = hmacSha256Hex(secret.toByteArray(Charsets.UTF_8), body)
            headers[OutboundWebhookConstants.SIGNATURE_HEADER] = "sha256=$digest"
        }
        return WebhookDelivery(
            url = target.url, label = target.label, event = event,
            body = body, headers = headers, timeout = target.timeout
        )
    }

    private fun enqueue(delivery: WebhookDelivery) {
        ensureWorkerStarted()
        inFlight.incrementAndGet()
        val offered = deliveryQueue.offer(delivery)
        if (!offered) {
            inFlight.decrementAndGet()
            Log.w(TAG, "outbound webhook queue full (${OutboundWebhookConstants.QUEUE_MAX_SIZE} pending) — dropping ${delivery.event} event for ${delivery.label}")
        }
    }

    private fun ensureWorkerStarted() {
        val current = worker
        if (current != null && current.isAlive) return
        synchronized(workerLock) {
            val again = worker
            if (again != null && again.isAlive) return
            val thread = Thread({ workerLoop() }, "outbound-webhooks")
            thread.isDaemon = true
            thread.start()
            worker = thread
        }
    }

    private fun workerLoop() {
        while (true) {
            val delivery = try {
                deliveryQueue.take()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            try {
                deliver(delivery)
            } catch (e: Exception) {
                Log.w(TAG, "outbound webhook delivery crashed (target=${delivery.label}): ${e.message}")
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    /**
     * POST, bounded retries ke saath (asal `_deliver`): connection error
     * aur 5xx par dobara (max 2 koshish, backoff 1.0s * koshish); 4xx aur
     * 3xx final hain (redirect follow nahi hota).
     */
    fun deliver(delivery: WebhookDelivery) {
        var lastError = ""
        for (attempt in 1..OutboundWebhookConstants.MAX_DELIVERY_ATTEMPTS) {
            val status = try {
                transport(delivery)
            } catch (e: Exception) {
                null
            }
            if (status != null && status in 200..299) {
                Log.d(TAG, "outbound webhook delivered: ${delivery.event} -> ${delivery.label} (HTTP $status)")
                return
            }
            if (status != null) {
                lastError = "HTTP $status"
                if (status in 300..399) {
                    Log.w(TAG, "outbound webhook target redirected (event=${delivery.event} target=${delivery.label}): $lastError — redirects are not followed; update the configured url")
                    return
                }
                if (status in 400..499) {
                    Log.w(TAG, "outbound webhook rejected (event=${delivery.event} target=${delivery.label}): $lastError — not retrying")
                    return
                }
            } else {
                lastError = "transport error"
            }
            if (attempt < OutboundWebhookConstants.MAX_DELIVERY_ATTEMPTS) {
                try {
                    Thread.sleep((OutboundWebhookConstants.RETRY_BACKOFF_SECONDS * attempt * 1000).toLong())
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
        Log.w(TAG, "outbound webhook delivery failed after ${OutboundWebhookConstants.MAX_DELIVERY_ATTEMPTS} attempt(s) (event=${delivery.event} target=${delivery.label}): $lastError")
    }

    companion object {
        private const val TAG = "OutboundWebhooks"

        /** Default transport — OkHttp, redirects band (asal `_NoRedirectHandler`). */
        fun defaultTransport(delivery: WebhookDelivery): Int? {
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .connectTimeout(delivery.timeout.toLong(), TimeUnit.SECONDS)
                .readTimeout(delivery.timeout.toLong(), TimeUnit.SECONDS)
                .writeTimeout(delivery.timeout.toLong(), TimeUnit.SECONDS)
                .build()
            return try {
                val requestBuilder = Request.Builder().url(delivery.url)
                    .post(delivery.body.toRequestBody("application/json".toMediaType()))
                for ((name, value) in delivery.headers) requestBuilder.header(name, value)
                client.newCall(requestBuilder.build()).execute().use { response -> response.code }
            } catch (e: Exception) {
                null
            }
        }

        /** HMAC-SHA256 hex (asal `hmac.new(secret, body, hashlib.sha256)`). */
        fun hmacSha256Hex(key: ByteArray, body: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            val digest = mac.doFinal(body)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append("%02x".format(b))
            return sb.toString()
        }
    }
}
