package com.hermes.agent.gateway.platforms.webhook

import com.hermes.agent.plugins.platforms.PlatformJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

// Prompt rendering + payload parsing — asal `gateway/platforms/
// webhook.py` (`_render_prompt`, `_render_delivery_extra`,
// `_parse_body`, event-type + delivery-id resolution) ka Android
// roop. Sab shuddh functions — fixture test yahin chalta hai.
//
// Template keys: `{dotted.key}` payload se, `{event_type}`,
// `{__raw__}` poora payload (4000 chars tak). Template khaali ho
// toh default prompt banta hai. Unknown key waisi ki waisi rehti
// hai (`{key}`) — kabhi crash nahi.

/** Template key regex — asal `_TEMPLATE_KEY_RE`. */
val WEBHOOK_TEMPLATE_KEY_REGEX = Regex("\\{([a-zA-Z0-9_.]+)\\}")

/** Asal repo format — `owner/repo` (github_comment delivery). */
val WEBHOOK_REPO_REGEX = Regex("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")

/** Asal default prompt me payload dump cap — 4000 chars. */
const val WEBHOOK_RAW_DUMP_MAX_CHARS = 4000

/** Asal template value dump cap — dict/list 2000 chars. */
const val WEBHOOK_VALUE_DUMP_MAX_CHARS = 2000

/**
 * Asal `_render_prompt` — dot-notation payload access.
 * Dict/list value JSON dump hoti hai (2000 chars tak), scalar
 * `str(value)`; missing key literal `{key}` rehta hai.
 */
fun renderWebhookPrompt(
    template: String,
    payload: JsonElement,
    eventType: String,
    routeName: String
): String {
    val payloadObj = payload as? JsonObject ?: JsonObject(emptyMap())
    if (template.isEmpty()) {
        val truncated = PlatformJson.encodeToString(JsonElement.serializer(), payload)
            .take(WEBHOOK_RAW_DUMP_MAX_CHARS)
        return "Webhook event '$eventType' on route '$routeName':\n\n```json\n$truncated\n```"
    }
    return WEBHOOK_TEMPLATE_KEY_REGEX.replace(template) { match ->
        val key = match.groupValues[1]
        when (key) {
            "__raw__" -> PlatformJson.encodeToString(JsonElement.serializer(), payload)
                .take(WEBHOOK_RAW_DUMP_MAX_CHARS)
            "event_type" -> eventType
            else -> resolveWebhookTemplateKey(key, payloadObj)
        }
    }
}

/** Ek `{dotted.key}` resolve karo — missing ho toh literal wapas. */
fun resolveWebhookTemplateKey(key: String, payload: JsonObject): String {
    var current: JsonElement = payload
    for (part in key.split(".")) {
        val obj = current as? JsonObject ?: return "{$key}"
        current = obj[part] ?: return "{$key}"
    }
    return when (current) {
        is JsonObject, is JsonArray ->
            PlatformJson.encodeToString(JsonElement.serializer(), current)
                .take(WEBHOOK_VALUE_DUMP_MAX_CHARS)
        is JsonPrimitive -> current.contentOrNull ?: "{$key}"
        else -> "{$key}"
    }
}

/**
 * Asal `_render_delivery_extra` — deliver_extra ki string values
 * prompt template ki tarah render hoti hain (payload se).
 */
fun renderDeliveryExtra(extra: Map<String, String>, payload: JsonElement): Map<String, String> =
    extra.mapValues { (_, value) -> renderWebhookPrompt(value, payload, "", "") }

/**
 * Asal `_parse_body` — pehle JSON, phir form-encoded; dono fail
 * hon toh null (asal `_UNPARSEABLE`).
 */
fun parseWebhookBody(rawBody: ByteArray): JsonElement? {
    val text = rawBody.toString(Charsets.UTF_8)
    runCatching {
        val parsed = PlatformJson.parseToJsonElement(text)
        // Sirf object/array payload JSON mana jata hai — lenient
        // parser bare scalar (`a=1&b=2` jaisa form text) ko bhi
        // string parse kar leta hai; woh form raasta hai, JSON nahi.
        // Asal `json.loads` strict hai, isliye yahan bhi wahi rule.
        if (parsed is JsonObject || parsed is JsonArray) return parsed
    }
    runCatching {
        val pairs = text.split("&").mapNotNull { pair ->
            val idx = pair.indexOf("=")
            if (idx < 0) return@mapNotNull null
            val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            k to JsonPrimitive(v)
        }
        if (pairs.isNotEmpty()) return JsonObject(pairs.toMap())
    }
    return null
}

/**
 * Event type — asal kram: `X-GitHub-Event`, `X-GitLab-Event`,
 * payload `event_type`, payload `type`, warna `"unknown"`.
 */
fun resolveWebhookEventType(headers: Map<String, String>, payload: JsonElement): String {
    val github = webhookHeader(headers, "X-GitHub-Event")
    if (github.isNotEmpty()) return github
    val gitlab = webhookHeader(headers, "X-GitLab-Event")
    if (gitlab.isNotEmpty()) return gitlab
    val obj = payload as? JsonObject
    val fromPayload = obj?.webhookString("event_type") ?: obj?.webhookString("type")
    if (!fromPayload.isNullOrEmpty()) return fromPayload
    return "unknown"
}

/**
 * Delivery id — asal kram: `X-GitHub-Delivery`, `svix-id`,
 * `webhook-id`, `X-Request-ID`, warna random UUID hex.
 */
fun resolveWebhookDeliveryId(headers: Map<String, String>): String {
    for (name in listOf("X-GitHub-Delivery", "svix-id", "webhook-id", "X-Request-ID")) {
        val v = webhookHeader(headers, name)
        if (v.isNotEmpty()) return v
    }
    return UUID.randomUUID().toString().replace("-", "")
}

/**
 * Asal `_WebhookDeliveryIdentity` — profile + route + delivery id
 * se collision-free identity; session chat id versioned canonical
 * JSON tuple ka base64url roop hai (`webhook:v2:<token>`).
 */
data class WebhookDeliveryIdentity(
    val profile: String,
    val route: String,
    val deliveryId: String
) {
    companion object {
        fun fromParts(profile: String?, route: String, deliveryId: String): WebhookDeliveryIdentity =
            WebhookDeliveryIdentity(
                profile = profile?.takeIf { it.isNotEmpty() } ?: "default",
                route = route,
                deliveryId = deliveryId
            )
    }

    /** Asal `session_chat_id` — delimiter ambiguity se safe. */
    val sessionChatId: String
        get() {
            val tuple = buildJsonArray {
                add(JsonPrimitive(profile))
                add(JsonPrimitive(route))
                add(JsonPrimitive(deliveryId))
            }
            val bytes = PlatformJson.encodeToString(JsonElement.serializer(), tuple)
                .toByteArray(Charsets.UTF_8)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            return "webhook:v2:$token"
        }
}

/** Session chat id wapas decode karo (debug/delivery ke liye). */
fun decodeWebhookSessionChatId(sessionChatId: String): WebhookDeliveryIdentity? {
    val token = sessionChatId.removePrefix("webhook:v2:")
    if (token == sessionChatId) return null
    return runCatching {
        val padded = token + "=".repeat((4 - token.length % 4) % 4)
        val json = String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
        val arr = PlatformJson.parseToJsonElement(json) as? JsonArray ?: return null
        if (arr.size != 3) return null
        WebhookDeliveryIdentity(
            profile = arr[0].jsonPrimitive.contentOrNull ?: return null,
            route = arr[1].jsonPrimitive.contentOrNull ?: return null,
            deliveryId = arr[2].jsonPrimitive.contentOrNull ?: return null
        )
    }.getOrNull()
}

/** Asal silence marker — agent ka "chup raho" jawab deliver nahi hota. */
fun isAutonomousSilenceResponse(content: String): Boolean {
    val trimmed = content.trim()
    if (trimmed.isEmpty()) return false
    val marker = "[SILENT]"
    val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return false
    return lines.first() == marker || lines.last() == marker
}

/** github_comment ke liye repo + PR number validate karo (asal `_deliver_github_comment`). */
fun validateGithubCommentTarget(repo: String, prNumber: String): String? {
    val prInt = prNumber.toIntOrNull() ?: return "Invalid pr_number"
    if (prInt <= 0) return "Invalid pr_number"
    if (!WEBHOOK_REPO_REGEX.matches(repo)) return "Invalid repo format"
    return null
}
