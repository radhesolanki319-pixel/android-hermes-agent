package com.hermes.agent.gateway.platforms.webhook

import kotlinx.serialization.json.JsonElement

// Normalized inbound event — asal `MessageEvent`
// (`gateway/platforms/event.py`) ka webhook hissa, Telegram ke
// `TelegramMessageEvent.kt` jaisa roop.
//
// Adapter ka kaam: provider ka kachcha webhook payload is roop me
// badalna, phir gateway/agent ko dena. Session routing isi se hoti
// hai: session = `webhook:v2:<base64url(profile, route,
// delivery_id)>` — asal `_WebhookDeliveryIdentity.session_chat_id`.
// `user_id` hamesha `webhook:<route>` hota hai (asal
// `toolsets_for_source` isi par key karta hai).

/** Andar aane wale webhook event ki kism — asal `MessageType.TEXT`. */
enum class WebhookInboundType { TEXT }

/** Message ka source — asal `SessionSource` ka webhook hissa. */
data class WebhookSource(
    /** Opaque per-delivery session id (`webhook:v2:...`). */
    val chatId: String,
    val chatName: String,
    /** Hamesha `"webhook"` (asal `chat_type="webhook"`). */
    val chatType: String = "webhook",
    /** Hamesha `webhook:<route>` (asal `user_id`). */
    val userId: String,
    val userName: String,
    /** Multiplex profile (null = default). */
    val profile: String? = null,
    /** Route ka naam. */
    val routeName: String
)

/** Normalized inbound event — agent ko yahi milta hai. */
data class WebhookInboundEvent(
    /** Model ko dikhne wala text (rendered prompt). */
    val text: String,
    val type: WebhookInboundType = WebhookInboundType.TEXT,
    val source: WebhookSource,
    /** Kachcha payload (JSON ya form-decoded). */
    val rawPayload: JsonElement,
    /** Delivery id — asal `message_id`. */
    val messageId: String,
    /** Provider event type (GitHub event, GitLab event, ...). */
    val eventType: String,
    /** Epoch seconds — asal `MessageEvent.timestamp`. */
    val timestampSeconds: Long = System.currentTimeMillis() / 1000,
    /** Route ki skills (asal `_apply_skills` ke baad bhi yaad rahe). */
    val skills: List<String> = emptyList(),
    /** Route ka deliver target (jawab ki leg ke liye). */
    val deliver: String = "log"
) {
    /** Session id — asal routing: opaque per-delivery chat id. */
    val sessionId: String get() = source.chatId
}

/**
 * Inbound event banao — asal `_spawn_agent_run` ka event hissa:
 * `chat_id` opaque per-delivery id, `chat_name` `webhook/<route>`,
 * `user_id` `webhook:<route>`, `user_name` route naam.
 */
fun buildWebhookInboundEvent(
    prompt: String,
    payload: JsonElement,
    eventType: String,
    deliveryId: String,
    route: WebhookRoute,
    profile: String?,
    timestampSeconds: Long = System.currentTimeMillis() / 1000
): WebhookInboundEvent {
    val identity = WebhookDeliveryIdentity.fromParts(profile, route.name, deliveryId)
    return WebhookInboundEvent(
        text = prompt,
        source = WebhookSource(
            chatId = identity.sessionChatId,
            chatName = "webhook/${route.name}",
            userId = "webhook:${route.name}",
            userName = route.name,
            profile = profile,
            routeName = route.name
        ),
        rawPayload = payload,
        messageId = deliveryId,
        eventType = eventType,
        timestampSeconds = timestampSeconds,
        skills = route.skills,
        deliver = route.deliver
    )
}
