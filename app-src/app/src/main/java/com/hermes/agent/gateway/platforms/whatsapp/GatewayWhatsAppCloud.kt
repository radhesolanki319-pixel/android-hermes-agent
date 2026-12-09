package com.hermes.agent.gateway.platforms.whatsapp

import com.hermes.agent.plugins.platforms.whatsapp.WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PATH
import com.hermes.agent.plugins.platforms.whatsapp.WhatsAppCloudAdapter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// WhatsApp Cloud — gateway ke andar bana adapter (asal
// `gateway/platforms/whatsapp_cloud.py`, `WhatsAppCloudAdapter`,
// 1064 lines) ka Android roop.
//
// ZAROORI BAAT — dobara port NAHI kiya gaya: asal gateway adapter
// pehle se pura ka pura port ho chuka hai, `plugins/platforms/
// whatsapp/` me (yeh §9 WhatsApp item ka hissa tha):
//   - WhatsAppCloudAdapter.kt  (959 lines — connect, verify,
//     signature, webhook, dispatch, interactive taps, media,
//     clarify/approval/slash-confirm, send)
//   - WhatsAppCloudClient.kt   (277 lines — Graph API client)
//   - WhatsAppSend.kt          (237 lines — sender + chunking)
//   - WhatsAppInboundEvent.kt  (301 lines — body-by-kind,
//     contentless kinds, message-type-by-kind)
//   - WhatsAppBehavior.kt      (352 lines — gating/mention/format)
//   - WhatsAppConfig.kt        (231 lines — `platforms.whatsapp_cloud`
//     section, Keystore se token)
//   - WhatsAppIdentity.kt      (120 lines — phone/LID/JID aliases)
// Kul 2777 lines. Asal ke har entry point ka native roop hai:
// `connect`, `_handle_verify` → `handleVerify`, `_verify_signature`
// → `verifySignature`, `_handle_webhook` → `handleWebhook`,
// `_dispatch_payload` → `dispatchPayload`, `_ingest_message` →
// `ingestMessage`, `_dispatch_interactive_reply` →
// `dispatchInteractiveReply`, `_collect_inbound_media` →
// `collectInboundMedia`/`downloadInboundMedia`, `_inject_document_text`
// → `injectDocumentText`, `_build_message_event_from_cloud` →
// `buildMessageEventFromCloud`, `send_clarify` → `sendClarify`,
// `_send_exec_approval_prompt` → `sendExecApprovalPrompt`,
// `send_slash_confirm` → `sendSlashConfirm`.
//
// Is file me sirf gateway ka registration seam hai: platform id,
// config section, aur woh teen routes jo gateway server ko is
// adapter se jodne hain. Koi logic yahan dobara nahi likha — sab
// delegate karta hai. HermesApp wiring pending hai.

/** Gateway me is adapter ka id — asal `Platform.WHATSAPP_CLOUD`. */
const val GATEWAY_WHATSAPP_CLOUD_PLATFORM_ID = "whatsapp_cloud"

/** Config section — asal `platforms.whatsapp_cloud`. */
const val GATEWAY_WHATSAPP_CLOUD_CONFIG_SECTION = "platforms.whatsapp_cloud"

/**
 * Gateway routes — asal aiohttp routes (`_handle_verify`,
 * `_handle_webhook`, `_handle_health`) ke native roop. Android par
 * phone public HTTPS endpoint nahi kholta, isliye yeh entry points
 * hain jinhe HermesApiServer se jodna hai (Telegram ke
 * `handleWebhookUpdate` jaisa). Secret ke bina webhook mana hota
 * hai (fail-closed — adapter ke andar).
 *
 * DM-only: group-shaped payload (`chat` field) ko asal ki tarah
 * refuse kiya jata hai — group ke liye Baileys WhatsApp adapter
 * istemal hota hai, Cloud nahi.
 */
class GatewayWhatsAppCloudRoutes(private val adapter: WhatsAppCloudAdapter) {

    /** Route table — (method, path) → handler ka naam. */
    fun routes(): List<Pair<String, String>> {
        val base = adapter.configPath()
        return listOf(
            "GET" to "$base/verify",
            "POST" to base,
            "GET" to "$base/health"
        )
    }

    /** Meta subscription handshake — asal `_handle_verify`. */
    fun handleVerify(query: Map<String, String>): Pair<Int, String> =
        adapter.handleVerify(query)

    /**
     * Inbound webhook — asal `_handle_webhook`. Signature header
     * `X-Hub-Signature-256` (`sha256=<hex>`) honi chahiye; galat ya
     * bina secret ke 503/403 adapter ke andar se aata hai.
     * Returns HTTP status.
     */
    suspend fun handleWebhook(rawBody: ByteArray, signatureHeader: String): Int =
        adapter.handleWebhook(rawBody, signatureHeader)

    /** Health payload — asal `_handle_health`. */
    fun health(): JsonObject = adapter.healthJson()
}

/**
 * Adapter ka webhook path — routes bandhne ke liye. Adapter ka
 * config private hai, isliye health payload se path padha jata hai
 * (wahi path jo config se aata hai); na mile toh default.
 */
fun WhatsAppCloudAdapter.configPath(): String =
    (healthJson()["webhook_path"] as? JsonPrimitive)
        ?.contentOrNull?.takeIf { it.isNotEmpty() }
        ?: WHATSAPP_CLOUD_DEFAULT_WEBHOOK_PATH
