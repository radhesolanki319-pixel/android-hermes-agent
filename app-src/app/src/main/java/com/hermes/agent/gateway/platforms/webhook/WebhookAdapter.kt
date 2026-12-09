package com.hermes.agent.gateway.platforms.webhook

import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

// Webhook adapter — asal `gateway/platforms/webhook.py`
// (`WebhookAdapter`, 983 lines) ka Android roop.
//
// Asal aiohttp server hai: HMAC-signed POST validate karta hai
// (GitHub, GitLab, Svix, Linear, generic), payload ko agent prompt
// me render karta hai, aur jawab wapas bhejta hai (`github_comment`
// ya koi bhi gateway platform). Routes `platforms.webhook.extra`
// me hain: events (header filter), secret (REQUIRED;
// `INSECURE_NO_AUTH` sirf loopback), prompt template, skills,
// deliver/deliver_extra, deliver_only, cron_job, mirror_to_session.
// Per-route rate limiting, idempotency cache, body-size caps.
//
// ANDROID FORM — phone public HTTPS endpoint nahi kholta, isliye
// yahan koi socket nahi khulta: `handleWebhook` entry point hai
// jo gateway route (`HermesApiServer`, Telegram ke
// `handleWebhookUpdate` jaisa) se judta hai. `host`/`port` sirf
// loopback check aur asal listener ki pehchan ke liye hain.
// Outbound delivery: `log` (sirf log), cross-platform (HermesApp
// live adapters se jodta hai), aur generic HTTP POST helper.
// HermesApp wiring pending hai.
//
// MS GRAPH — ALAG SURFACE: `msgraph_webhook.py` is adapter ka
// hissa NAHI hai. Woh Microsoft Graph change notifications ka
// apna adapter hai (apna port 8646, `client_state` secret,
// validationToken handshake, CIDR allowlist, `accepted_resources`)
// — is generic adapter me merge karna galat hoga. Uska alag port
// banta hai jab zaroorat ho; yahan sirf yeh note hai.
//
// DELIBERATE OMISSIONS (asal se, wajah ke saath):
//  - `github_comment` delivery: asal `gh` CLI chalata hai —
//    Android par `gh` CLI nahi hota, isliye `send()` us par typed
//    failure deta hai (fail-closed, kabhi silent success nahi).
//  - Route `script`: asal shell/python chalata hai — Android app
//    kabhi arbitrary shell command nahi chalati, isliye script
//    execution nahi hai; script wali route ka event `script`
//    wajah se ignore hota hai, jab tak HermesApp safe in-app
//    transform (`WebhookScriptRunner`) na jode.
//  - Dynamic routes (`webhook_subscriptions.json` hot-reload):
//    Android par Hermes home file store nahi hai; routes sirf
//    `WebhookAdapterConfig` se aate hain (HermesApp deta hai).
//  - `/p/<profile>/` shared-listener ingress: profile prefix
//    parse hota hai aur route binding check hoti hai; served
//    profiles ki list gateway route layer ke paas hai (wiring
//    pending) — adapter unknown profile ko route-mismatch 404
//    deta hai, kabhi doosre profile ki route serve nahi karta.
//
// AUTH — HMAC secret per route (global fallback); missing/blank/
// non-string secret fail-closed (403 bhi, startup validation bhi).
// `INSECURE_NO_AUTH` sirf loopback host par. Authorization seam:
// `MessagingAuthorizer` platform `"webhook"` ko trusted inbound
// manta hai (HMAC-verified, koi human sender nahi) — wahi file
// `messaging/MessagingAuthz.kt` me hai, yahan edit nahi hua.

/** HTTP jawab — status + JSON body string. */
data class WebhookHttpResponse(val status: Int, val body: String) {
    companion object {
        fun json(status: Int, obj: JsonObject): WebhookHttpResponse =
            WebhookHttpResponse(status, PlatformJson.encodeToString(JsonObject.serializer(), obj))

        fun error(message: String, status: Int): WebhookHttpResponse =
            json(status, buildJsonObject { put("error", message) })
    }
}

/** Send ka natija — asal `SendResult` ka webhook hissa. */
data class WebhookSendResult(
    val success: Boolean,
    val messageId: String? = null,
    val error: String? = null,
    val retryable: Boolean = false,
    /** Asal `error_kind` — too_long / bad_format / forbidden / not_found / rate_limited / transient / unknown. */
    val errorKind: String? = null
) {
    companion object {
        fun ok(messageId: String? = null) = WebhookSendResult(success = true, messageId = messageId)
        fun failed(error: String, kind: String? = null, retryable: Boolean = false) =
            WebhookSendResult(success = false, error = error, errorKind = kind, retryable = retryable)
    }
}

/** Ek delivery ka stored context — asal `_delivery_info` entry. */
data class WebhookDeliveryInfo(
    val deliver: String,
    val deliverExtra: Map<String, String>,
    val profile: String?,
    val route: String,
    val mirror: Boolean
)

/** Cross-platform deliver seam — HermesApp live adapter se jodta hai. */
typealias WebhookCrossPlatformDeliver = suspend (
    platform: String,
    chatId: String,
    content: String,
    threadId: String?
) -> WebhookSendResult

/** Cron job fire seam — HermesApp cron scheduler se jodta hai. */
typealias WebhookCronTrigger = (jobRef: String, eventContext: String) -> Unit

/** Mirror seam — delivered jawab target chat ke transcript me likho. */
typealias WebhookMirrorDelivery = (platform: String, chatId: String, content: String, route: String) -> Unit

/**
 * Webhook adapter.
 *
 * @param config routes + secrets (HermesApp user-saved config/Keystore se).
 * @param onAgentEvent agent-mode event → gateway/agent run (HermesApp
 *   `HermesAgent` / gateway runner se jodta hai). Null = agent-mode
 *   events 503 (wiring pending, kabhi silent drop nahi).
 * @param crossPlatformDeliver `deliver=<platform>` jawab ka raasta.
 * @param cronTrigger `cron_job` route ka raasta.
 * @param scriptRunner safe in-app script transform; null = script routes drop.
 * @param filterFileValues `in_file` filter values ka seam.
 * @param skillApplier prompt me skill inject karo (default passthrough —
 *   asal `build_skill_invocation_message` agent layer ke paas hai).
 * @param mirrorDelivery mirror_to_session ka raasta (default no-op).
 * @param http generic outbound POST ke liye OkHttp client.
 * @param log logger (default chup).
 */
class WebhookAdapter(
    private val config: WebhookAdapterConfig,
    private val onAgentEvent: (suspend (WebhookInboundEvent) -> Unit)? = null,
    private val crossPlatformDeliver: WebhookCrossPlatformDeliver? = null,
    private val cronTrigger: WebhookCronTrigger? = null,
    private val scriptRunner: WebhookScriptRunner? = null,
    filterFileValues: WebhookFilterFileValues? = null,
    private val skillApplier: (prompt: String, skills: List<String>) -> String = { prompt, _ -> prompt },
    private val mirrorDelivery: WebhookMirrorDelivery? = null,
    private val http: OkHttpClient = defaultPlatformHttpClient(),
    private val log: (String) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val filterProcessor = WebhookRouteFilterProcessor(filterFileValues)
    private val coalescer = WebhookCoalescer(scope, dispatch = { pending -> settleCoalesced(pending) })

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    /** Delivery info — asal `_delivery_info` (send() har baar `.get()` se padhta hai, kabhi pop nahi). */
    private val deliveryInfo = LinkedHashMap<String, WebhookDeliveryInfo>()
    private val deliveryInfoCreated = LinkedHashMap<String, Long>()

    /** Idempotency — asal `_seen_deliveries` (route/profile-qualified identity). */
    private val seenDeliveries = LinkedHashMap<WebhookDeliveryIdentity, Long>()
    private var seenDeliveriesNextPruneAtMs: Long = 0

    /** Per-route rate hits — asal `_rate_counts` (60s window). */
    private val rateCounts = HashMap<String, ArrayDeque<Long>>()

    /** Legacy V1 warning — asal `_v1_signature_warned` (route par ek baar). */
    private val v1WarnedRoutes = HashSet<String>()

    // -- Lifecycle ------------------------------------------------------

    /**
     * Asal `connect()` — yahan socket nahi khulta (Android form);
     * sirf config validate karke CONNECTED hota hai. Galat route
     * ho toh false + `fatalError` (asal startup par crash karta hai).
     */
    fun connect(): Boolean {
        state = PlatformConnectionState.CONNECTING
        try {
            validateWebhookConfig(config)
        } catch (e: IllegalArgumentException) {
            fatalError = e.message
            state = PlatformConnectionState.DISCONNECTED
            log("[webhook] Config invalid: ${e.message}")
            return false
        }
        state = PlatformConnectionState.CONNECTED
        log("[webhook] Ready — routes: ${config.routes.keys.joinToString(", ").ifEmpty { "(none)" }}")
        return true
    }

    /** Asal `disconnect()` — coalesced buffer dispatch karke band karo. */
    fun disconnect() {
        coalescer.flush()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    /** Health payload — asal `GET /health`. */
    fun healthJson(): JsonObject = buildJsonObject {
        put("status", "ok")
        put("platform", "webhook")
    }

    /** Routes — gateway route table ke liye (asal aiohttp routes). */
    fun routes(): List<Pair<String, String>> = listOf(
        "GET" to "/health",
        "POST" to "/webhooks/{route}",
        "POST" to "/p/{profile}/webhooks/{route}"
    )

    // -- Inbound --------------------------------------------------------

    /**
     * Asal `_handle_webhook` — `POST /webhooks/{route}` ya
     * `POST /p/{profile}/webhooks/{route}`. Gateway route layer
     * method/path/headers/body deta hai; yeh function poora
     * pipeline chalata hai aur HTTP status + JSON body deta hai.
     * Koi bhi galti generic error deti hai (adapter detail leak nahi).
     */
    suspend fun handleWebhook(
        method: String,
        path: String,
        headers: Map<String, String>,
        rawBody: ByteArray,
        nowMillis: Long = System.currentTimeMillis()
    ): WebhookHttpResponse {
        if (state == PlatformConnectionState.FATAL) {
            return WebhookHttpResponse.error("Webhook adapter is not running", 503)
        }
        if (method.uppercase() != "POST") {
            return WebhookHttpResponse.error("Method not allowed", 405)
        }
        val (routeName, requestProfile) = parseWebhookPath(path)
            ?: return WebhookHttpResponse.error("Unknown route", 404)
        val route = config.routes[routeName]
        if (route == null) {
            return WebhookHttpResponse.error("Unknown route: $routeName", 404)
        }
        if (!routeAllowsProfile(route, requestProfile)) {
            // Profile mismatch unknown-route jaisa dikhta hai — route
            // bindings enumerate nahi hote (asal jaisa).
            return WebhookHttpResponse.error("Unknown route: $routeName", 404)
        }
        if (!route.enabled) {
            return WebhookHttpResponse.error("Route disabled: $routeName", 403)
        }
        // Auth-before-body: size cap, phir HMAC-validate.
        if (rawBody.size > config.maxBodyBytes) {
            return WebhookHttpResponse.error("Payload too large", 413)
        }
        val secret = route.effectiveSecret(config.globalSecret)
        if (!isUsableWebhookSecret(secret)) {
            log("[webhook] Route $routeName HMAC secret missing; refusing request")
            return WebhookHttpResponse.error("Webhook route is missing an HMAC secret", 403)
        }
        val secretStr = secret as String
        if (secretStr != WEBHOOK_INSECURE_NO_AUTH) {
            when (val result = validateWebhookSignature(headers, rawBody, secretStr, nowMillis / 1000)) {
                is WebhookSignatureResult.Valid -> Unit
                is WebhookSignatureResult.ValidLegacyV1 -> {
                    if (v1WarnedRoutes.add(routeName)) {
                        log("[webhook] Route '$routeName' uses legacy body-only HMAC (no timestamp), " +
                            "which is vulnerable to replay attacks. Switch to 'X-Webhook-Signature-V2'.")
                    }
                }
                is WebhookSignatureResult.Invalid -> {
                    log("[webhook] Invalid signature for route $routeName: ${result.reason}")
                    return WebhookHttpResponse.error("Invalid signature", 401)
                }
            }
        } else if (!isLoopbackHost(config.host)) {
            // Defense in depth — startup validation bhi yahi rokta hai.
            return WebhookHttpResponse.error("Webhook route is missing an HMAC secret", 403)
        }
        // Rate limiting (auth ke baad).
        if (!recordRateLimitHit(routeName, nowMillis)) {
            return WebhookHttpResponse.error("Rate limit exceeded", 429)
        }
        val payload = parseWebhookBody(rawBody)
            ?: return WebhookHttpResponse.error("Cannot parse body", 400)
        val eventType = resolveWebhookEventType(headers, payload)
        if (route.events.isNotEmpty() && eventType !in route.events) {
            return WebhookHttpResponse.json(200, buildJsonObject {
                put("status", "ignored")
                put("event", eventType)
            })
        }
        if (!filterProcessor.routeFiltersMatch(route, payload, eventType, headers)) {
            return WebhookHttpResponse.json(200, buildJsonObject {
                put("status", "ignored")
                put("reason", "filter")
                put("route", routeName)
            })
        }
        var effectivePayload = payload
        val payloadObj = payload as? JsonObject ?: JsonObject(emptyMap())
        if (route.script != null) {
            val runner = scriptRunner
            if (runner == null) {
                // Android par shell nahi — script wali route fail-closed drop.
                log("[webhook] Route $routeName has a script but no script runner is wired; ignoring event")
                return WebhookHttpResponse.json(200, buildJsonObject {
                    put("status", "ignored")
                    put("reason", "script")
                    put("route", routeName)
                })
            }
            val (keep, transformed) = runCatching { runner(route.script, payloadObj) }
                .getOrElse { false to null }
            if (!keep || transformed == null) {
                return WebhookHttpResponse.json(200, buildJsonObject {
                    put("status", "ignored")
                    put("reason", "script")
                    put("route", routeName)
                })
            }
            effectivePayload = transformed
        }
        var prompt = renderWebhookPrompt(route.prompt, effectivePayload, eventType, routeName)
        if (route.skills.isNotEmpty() && route.cronJob == null) {
            prompt = skillApplier(prompt, route.skills)
        }
        // Agent-mode route par sink na ho toh 503 — idempotency
        // record karne se PEHLE, taaki retry duplicate na bane.
        if (route.cronJob == null && !route.deliverOnly && onAgentEvent == null) {
            return WebhookHttpResponse.error("Agent sink not wired", 503)
        }
        val deliveryId = resolveWebhookDeliveryId(headers)
        val nowSeconds = nowMillis / 1000.0
        val identity = WebhookDeliveryIdentity.fromParts(requestProfile, routeName, deliveryId)
        if (!recordDeliveryId(identity, nowMillis)) {
            return WebhookHttpResponse.json(200, buildJsonObject {
                put("status", "duplicate")
                put("delivery_id", deliveryId)
            })
        }
        if (route.cronJob != null) {
            return handleCronTrigger(prompt, route, routeName, eventType, deliveryId, requestProfile)
        }
        if (route.deliverOnly) {
            return handleDeliverOnly(prompt, effectivePayload, route, routeName, eventType, deliveryId, requestProfile)
        }
        val coalesce = route.coalesce
        if (coalesce != null && coalescer.enqueue(
                routeName = routeName,
                coalesce = coalesce,
                payload = effectivePayload,
                eventType = eventType,
                prompt = prompt,
                deliveryId = deliveryId,
                nowSeconds = nowSeconds,
                profile = requestProfile
            )
        ) {
            return WebhookHttpResponse.json(202, buildJsonObject {
                put("status", "coalesced")
                put("route", routeName)
                put("event", eventType)
                put("delivery_id", deliveryId)
            })
        }
        return dispatchAgentRun(effectivePayload, prompt, deliveryId, nowMillis, route, routeName, requestProfile, eventType)
    }

    /**
     * Asal `_route_allows_profile` — profile omit ho toh default se
     * bandha hai; explicit null/blank/non-string fail-closed.
     */
    fun routeAllowsProfile(route: WebhookRoute, requestProfile: String?): Boolean {
        val configured = route.profile?.trim()?.takeIf { it.isNotEmpty() } ?: "default"
        if (route.profile != null && route.profile.isBlank()) return false
        return configured == (requestProfile?.trim()?.takeIf { it.isNotEmpty() } ?: "default")
    }

    /** Path se route + profile nikalo — `/webhooks/{r}` ya `/p/{p}/webhooks/{r}`. */
    fun parseWebhookPath(path: String): Pair<String, String?>? {
        val clean = path.trim().trimEnd('/').split("/").filter { it.isNotEmpty() }
        if (clean.size == 2 && clean[0] == "webhooks") {
            return clean[1] to null
        }
        if (clean.size == 4 && clean[0] == "p" && clean[2] == "webhooks") {
            return clean[3] to clean[1]
        }
        return null
    }

    /** Asal `_handle_cron_trigger` — existing cron job fire karo, 202 turant. */
    private fun handleCronTrigger(
        prompt: String,
        route: WebhookRoute,
        routeName: String,
        eventType: String,
        deliveryId: String,
        profile: String?
    ): WebhookHttpResponse {
        val jobRef = route.cronJob ?: return WebhookHttpResponse.error("Missing cron job", 500)
        val trigger = cronTrigger
        if (trigger == null) {
            log("[webhook] cron-trigger route $routeName has no cron trigger wired")
            return WebhookHttpResponse.error("Cron trigger not wired", 502)
        }
        val eventContext = "This run was triggered by webhook event '$eventType' on route '$routeName' " +
            "(not the schedule).\n\n$prompt"
        scope.launch {
            runCatching { trigger(jobRef, eventContext) }
                .onFailure { log("[webhook] cron-trigger failed job=$jobRef route=$routeName: ${it.message}") }
        }
        return WebhookHttpResponse.json(202, buildJsonObject {
            put("status", "accepted")
            put("route", routeName)
            put("cron_job", jobRef)
            put("event", eventType)
            put("delivery_id", deliveryId)
        })
    }

    /** Asal `_handle_deliver_only` — rendered prompt hi message hai, agent nahi. */
    private suspend fun handleDeliverOnly(
        prompt: String,
        payload: JsonElement,
        route: WebhookRoute,
        routeName: String,
        eventType: String,
        deliveryId: String,
        profile: String?
    ): WebhookHttpResponse {
        val delivery = WebhookDeliveryInfo(
            deliver = route.deliver,
            deliverExtra = renderDeliveryExtra(route.deliverExtra, payload),
            profile = profile,
            route = routeName,
            mirror = route.mirrorToSession
        )
        val result = runCatching { directDeliver(prompt, delivery) }
            .getOrElse { WebhookSendResult.failed(it.message ?: it.javaClass.simpleName) }
        if (result.success) {
            return WebhookHttpResponse.json(200, buildJsonObject {
                put("status", "delivered")
                put("route", routeName)
                put("target", delivery.deliver)
                put("delivery_id", deliveryId)
            })
        }
        log("[webhook] direct-deliver target rejected route=$routeName target=${delivery.deliver} error=${result.error}")
        return WebhookHttpResponse.json(502, buildJsonObject {
            put("status", "error")
            put("error", "Delivery failed")
            put("delivery_id", deliveryId)
        })
    }

    /** Asal `_dispatch_agent_run` — agent run spawn karo, 202 turant. */
    private fun dispatchAgentRun(
        payload: JsonElement,
        prompt: String,
        deliveryId: String,
        nowMillis: Long,
        route: WebhookRoute,
        routeName: String,
        profile: String?,
        eventType: String
    ): WebhookHttpResponse {
        val sink = onAgentEvent
        if (sink == null) {
            return WebhookHttpResponse.error("Agent sink not wired", 503)
        }
        spawnAgentRun(payload, prompt, deliveryId, nowMillis, route, routeName, profile, eventType)
        return WebhookHttpResponse.json(202, buildJsonObject {
            put("status", "accepted")
            put("route", routeName)
            put("event", eventType)
            put("delivery_id", deliveryId)
        })
    }

    /**
     * Asal `_spawn_agent_run` — delivery info record karo aur agent
     * run fire karo (immediate + coalesced dono raaste yahi aate hain).
     */
    private fun spawnAgentRun(
        payload: JsonElement,
        prompt: String,
        deliveryId: String,
        nowMillis: Long,
        route: WebhookRoute,
        routeName: String,
        profile: String?,
        eventType: String
    ) {
        val identity = WebhookDeliveryIdentity.fromParts(profile, routeName, deliveryId)
        deliveryInfo[identity.sessionChatId] = WebhookDeliveryInfo(
            deliver = route.deliver,
            deliverExtra = renderDeliveryExtra(route.deliverExtra, payload),
            profile = profile,
            route = routeName,
            mirror = route.mirrorToSession
        )
        deliveryInfoCreated[identity.sessionChatId] = nowMillis
        pruneDeliveryInfo(nowMillis)
        val event = buildWebhookInboundEvent(prompt, payload, eventType, deliveryId, route, profile)
        scope.launch {
            runCatching { onAgentEvent?.invoke(event) }
                .onFailure { log("[webhook] Agent run failed route=$routeName delivery=$deliveryId: ${it.message}") }
        }
    }

    /** Coalesced group settle — asal `_settle` via `_spawn_agent_run`. */
    private fun settleCoalesced(pending: WebhookPendingEvent) {
        val route = config.routes[pending.routeName] ?: return
        spawnAgentRun(
            payload = pending.payload,
            prompt = pending.promptWithNote(),
            deliveryId = pending.deliveryId,
            nowMillis = System.currentTimeMillis(),
            route = route,
            routeName = pending.routeName,
            profile = pending.profile,
            eventType = pending.eventType
        )
    }

    /** Pending coalesced groups abhi dispatch karo (disconnect par). */
    fun flushCoalesced() = coalescer.flush()

    // -- Outbound -------------------------------------------------------

    /**
     * Asal `send()` — agent ke jawab ko stored delivery info wale
     * target par bhejo. `chat_id` opaque per-delivery session id hai;
     * info `.get()` se padhi jati hai, kabhi pop nahi hoti (interim
     * + final dono sends isi se chalte hain).
     */
    suspend fun send(
        chatId: String,
        content: String,
        replyTo: String? = null,
        metadata: Map<String, Any?>? = null
    ): WebhookSendResult {
        if (isAutonomousSilenceResponse(content)) {
            log("[webhook] Response for $chatId is a silence marker — not delivering")
            return WebhookSendResult.ok()
        }
        val delivery = deliveryInfo[chatId]
            ?: return WebhookSendResult.failed("No delivery info for chat $chatId", kind = "not_found")
        return directDeliver(content, delivery)
    }

    /** Asal `_direct_deliver` — agent-mode `send()` aur deliver_only dono yahi aate hain. */
    suspend fun directDeliver(content: String, delivery: WebhookDeliveryInfo): WebhookSendResult {
        return when (val target = delivery.deliver) {
            "log" -> {
                log("[webhook] Response for ${delivery.route}: ${content.take(200)}")
                WebhookSendResult.ok()
            }
            "github_comment" -> {
                // Asal `gh` CLI chalata hai — Android par `gh` CLI
                // nahi hota. Fail-closed typed failure, kabhi silent success nahi.
                WebhookSendResult.failed("github_comment delivery needs the gh CLI, not available on Android", kind = "unknown")
            }
            else -> deliverCrossPlatform(target, content, delivery)
        }
    }

    /** Asal `_deliver_cross_platform` — HermesApp ke live adapter se jawab bhejo. */
    private suspend fun deliverCrossPlatform(
        platformName: String,
        content: String,
        delivery: WebhookDeliveryInfo
    ): WebhookSendResult {
        val deliverer = crossPlatformDeliver
        if (deliverer == null) {
            return WebhookSendResult.failed("No gateway runner for cross-platform delivery", kind = "unknown")
        }
        if (platformName !in WEBHOOK_BUILTIN_DELIVER_PLATFORMS) {
            return WebhookSendResult.failed("Unknown deliver type: $platformName", kind = "unknown")
        }
        val extra = delivery.deliverExtra
        val chatId = extra["chat_id"].orEmpty()
        if (chatId.isEmpty()) {
            return WebhookSendResult.failed("No chat_id or home channel for $platformName", kind = "not_found")
        }
        val threadId = extra["message_thread_id"] ?: extra["thread_id"]
        val result = runCatching { deliverer(platformName, chatId, content, threadId) }
            .getOrElse { WebhookSendResult.failed(it.message ?: it.javaClass.simpleName, kind = "transient", retryable = true) }
        if (result.success) maybeMirrorDelivery(platformName, chatId, content, delivery, threadId)
        return result
    }

    /**
     * Asal `_mirror_delivery` — best-effort mirror, kabhi raise
     * nahi (delivered message mirror fail par failed nahi hota).
     */
    private fun maybeMirrorDelivery(
        platformName: String,
        chatId: String,
        content: String,
        delivery: WebhookDeliveryInfo,
        threadId: String?
    ) {
        if (!delivery.mirror) return
        runCatching {
            mirrorDelivery?.invoke(platformName, chatId, "[Webhook delivery: ${delivery.route}]\n$content", delivery.route)
        }
    }

    /**
     * Generic outbound POST — relay/gateway ke liye JSON body kisi
     * URL par bhejo (asal `httpx.post(json=...)` ka roop).
     * Yeh `deliver=<platform>` ka replacement NAHI hai — sirf woh
     * jagah jahan HermesApp ko seedha HTTP POST chahiye.
     */
    suspend fun deliverHttpPost(url: String, jsonBody: String, headers: Map<String, String> = emptyMap()): WebhookSendResult {
        val result = platformPostJson(http, url, jsonBody, headers)
        return when (result) {
            is com.hermes.agent.plugins.platforms.PlatformHttpResult.Ok ->
                WebhookSendResult.ok()
            is com.hermes.agent.plugins.platforms.PlatformHttpResult.Error ->
                WebhookSendResult.failed("HTTP ${result.status}: ${result.message}", kind = "transient", retryable = result.status >= 500 || result.status == 0)
        }
    }

    /** Asal `get_chat_info`. */
    fun getChatInfo(chatId: String): Map<String, Any?> =
        mapOf("name" to chatId, "type" to "webhook", "chat_id" to chatId)

    /**
     * Asal `toolsets_for_source` — `user_id` exactly
     * `webhook:<route>` ho toh us route ke toolsets; warna null.
     * `chat_id` par key nahi karte (delivery id + `:` wale route
     * naam split ko ambiguous banate hain, GHSA-2fmg-cjqm-hhrj).
     */
    fun toolsetsForSource(userId: String): List<String>? {
        if (!userId.startsWith("webhook:")) return null
        val route = config.routes[userId.removePrefix("webhook:")] ?: return null
        return route.toolsets.ifEmpty { null }
    }

    // -- Rate limit / idempotency / prune -------------------------------

    /** Asal `_record_rate_limit_hit` — window me abhi bhi limit ke andar ho toh true. */
    fun recordRateLimitHit(routeName: String, nowMillis: Long): Boolean {
        val window = rateCounts.getOrPut(routeName) { ArrayDeque() }
        val cutoff = nowMillis - (WEBHOOK_RATE_WINDOW_SECONDS * 1000).toLong()
        while (window.isNotEmpty() && window.first() < cutoff) window.removeFirst()
        if (window.size >= config.rateLimitPerMinute) return false
        window.addLast(nowMillis)
        return true
    }

    /** Asal `_record_delivery_id` — naya delivery ho toh true (duplicate → false). */
    fun recordDeliveryId(identity: WebhookDeliveryIdentity, nowMillis: Long): Boolean {
        val seenAt = seenDeliveries[identity]
        if (seenAt != null && nowMillis - seenAt < WEBHOOK_IDEMPOTENCY_TTL_SECONDS * 1000) return false
        if (seenAt != null) seenDeliveries.remove(identity)
        seenDeliveries[identity] = nowMillis
        if (seenDeliveries.size > maxOf(config.rateLimitPerMinute * 2, 128)) {
            pruneSeenDeliveries(nowMillis)
        }
        return true
    }

    /** Asal `_prune_seen_deliveries` — kabhi-kabhi expire hue ids hatao. */
    fun pruneSeenDeliveries(nowMillis: Long) {
        if (nowMillis < seenDeliveriesNextPruneAtMs) return
        val cutoff = nowMillis - WEBHOOK_IDEMPOTENCY_TTL_SECONDS * 1000
        val expired = seenDeliveries.entries.filter { it.value < cutoff }.map { it.key }
        for (key in expired) seenDeliveries.remove(key)
        seenDeliveriesNextPruneAtMs = nowMillis +
            minOf(60_000L, maxOf(1_000L, WEBHOOK_IDEMPOTENCY_TTL_SECONDS * 1000 / 10))
    }

    /** Asal `_prune_delivery_info` — TTL se purani delivery info hatao. */
    fun pruneDeliveryInfo(nowMillis: Long) {
        val cutoff = nowMillis - WEBHOOK_IDEMPOTENCY_TTL_SECONDS * 1000
        val expired = deliveryInfoCreated.entries.filter { it.value < cutoff }.map { it.key }
        for (key in expired) {
            deliveryInfo.remove(key)
            deliveryInfoCreated.remove(key)
        }
    }

    /** Inspection ke liye — kitni delivery info / seen ids hain. */
    fun deliveryInfoSize(): Int = deliveryInfo.size
    fun seenDeliveriesSize(): Int = seenDeliveries.size
    fun pendingCoalesceGroups(): Int = coalescer.pendingGroups().size
}
