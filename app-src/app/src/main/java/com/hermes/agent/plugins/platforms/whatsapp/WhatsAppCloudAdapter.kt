package com.hermes.agent.plugins.platforms.whatsapp

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// WhatsApp Cloud API adapter — asal `gateway/platforms/whatsapp_cloud.py`
// (`WhatsAppCloudAdapter`, 1064 lines) ka Android roop.
//
// PARITY ITEM NOTE — kaun sa transport: asal `plugins/platforms/whatsapp/`
// Baileys bridge par chalta hai (Node.js WhatsApp Web client, local
// HTTP API). Android par Node.js nahi chalta, isliye bridge spawn
// karna mumkin nahi. Imaandaar Android roop wahi hai jo asal me bhi
// WhatsApp ka doosra official transport hai: **WhatsApp Cloud API**
// (Meta Graph API, HTTPS + OkHttp). Dono transport ek hi behavior
// share karte hain (`WhatsAppBehaviorMixin` → `WhatsAppBehavior.kt`),
// isliye gating / mention / formatting / chunking wahi hai. Baileys
// bridge ka *protocol* (HTTP endpoints + message mapping +
// standalone send) `WhatsAppBridgeClient.kt` me alag se port hai —
// node process spawn / npm / pidfile Android par nahi hote.
//
// Connection:
//  - Outbound: Graph `POST /<apiVersion>/<phoneId>/messages`.
//  - Inbound: Meta webhook POST. Android par phone ka public HTTPS
//    endpoint nahi hota — isliye adapter khud server bind nahi
//    karta; `handleVerify` / `handleWebhook` entry points hain jinhe
//    HermesApp gateway route (`HermesApiServer`) se jodta hai
//    (Telegram ke `handleWebhookUpdate` jaisa). Secret ke bina
//    webhook mana hota hai (fail-closed).
//  - Token/secret sirf Keystore/config se aate hain — kabhi code me nahi.
//
// Adapter haal — gateway ko dikhta hai.
enum class WhatsAppConnectionState { DISCONNECTED, CONNECTING, CONNECTED, DEGRADED, FATAL }

/** Wamid dedup cache — asal `WAMID_DEDUP_CACHE_SIZE` 5000. */
const val WHATSAPP_WAMID_DEDUP_CACHE_SIZE = 5000

/** Interactive state cache — asal `INTERACTIVE_STATE_CACHE_SIZE` 1000. */
const val WHATSAPP_INTERACTIVE_STATE_CACHE_SIZE = 1000

/** i18n labels — asal `t("platform.whatsapp.*")`; native me seedha text. */
const val WHATSAPP_CLARIFY_OTHER_TITLE = "Other"
const val WHATSAPP_CLARIFY_OTHER_DESCRIPTION = "Type a custom answer"
const val WHATSAPP_CLARIFY_LIST_BUTTON = "Choose"
const val WHATSAPP_CLARIFY_LIST_SECTION = "Options"
const val WHATSAPP_CLARIFY_TYPE_ANSWER = "Type your answer as a message."
const val WHATSAPP_APPROVE_BUTTON = "Approve"
const val WHATSAPP_DENY_BUTTON = "Deny"
const val WHATSAPP_APPROVED_TEXT = "Approved."
const val WHATSAPP_DENIED_TEXT = "Denied."
const val WHATSAPP_APPROVAL_EXPIRED_TEXT = "That approval has expired."
const val WHATSAPP_SLASH_CONFIRM_ONCE = "Once"
const val WHATSAPP_SLASH_CONFIRM_ALWAYS = "Always"
const val WHATSAPP_SLASH_CONFIRM_CANCEL = "Cancel"

/**
 * Bheje hue messages ka chhota index — asal `rich_sent_store` ka
 * native roop (memory me, FIFO-capped): Meta ke inbound `context`
 * me sirf quoted message ki id hoti hai, text/mime nahi — isliye
 * apne bheje hue text/media yahan darj hote hain taaki quote ka
 * jawab ban sake.
 */
class WhatsAppSentIndex(private val maxEntries: Int = 1000) {
    private val texts = LinkedHashMap<Pair<String, String>, String>()
    private val media = LinkedHashMap<Pair<String, String>, List<Pair<String, String>>>()

    @Synchronized
    fun record(chatId: String, messageId: String, text: String) {
        texts[chatId to messageId] = text
        trim()
    }

    @Synchronized
    fun recordMedia(chatId: String, messageId: String, items: List<Pair<String, String>>) {
        media[chatId to messageId] = items
        trim()
    }

    @Synchronized
    fun lookup(chatId: String, messageId: String?): String? =
        messageId?.let { texts[chatId to it] }

    @Synchronized
    fun lookupMedia(chatId: String, messageId: String?): List<Pair<String, String>> =
        messageId?.let { media[chatId to it] } ?: emptyList()

    private fun trim() {
        while (texts.size > maxEntries) {
            texts.entries.firstOrNull()?.let { texts.remove(it.key) } ?: break
        }
        while (media.size > maxEntries) {
            media.entries.firstOrNull()?.let { media.remove(it.key) } ?: break
        }
    }
}

/**
 * WhatsApp Cloud adapter.
 *
 * @param onMessage inbound event → agent ka jawab (HermesApp
 *   `HermesAgent.runConversation(sessionId, text)` se jodta hai aur
 *   `TurnResult.finalMessage.content` wapas deta hai). Null matlab
 *   jawab nahi (observed-only message).
 * @param sessionDir lid-mapping files ki jagah (alias expansion);
 *   null = files nahi (expansion sirf normalized input).
 * @param clarifyResolver clarify tap ka resolver — HermesApp deta
 *   hai (`clarify_id`, choice title) → true = resolve hua.
 * @param markClarifyAwaitingText "Other" tap par entry ko
 *   text-capture mode me daalo → true = flip hua.
 * @param approvalResolver approval tap ka resolver — (sessionKey,
 *   approve/deny) → waiter count (0 = pehle se resolve/expired).
 * @param slashConfirmResolver slash-confirm tap ka resolver —
 *   (sessionKey, confirmId, once/always/cancel) → jawab text.
 * @param httpClient custom OkHttp — null = default client.
 */
class WhatsAppCloudAdapter(
    private val config: WhatsAppCloudConfig,
    private val onMessage: suspend (WhatsAppInboundEvent) -> String?,
    private val mediaCacheDir: File? = config.mediaCacheDir,
    private val sessionDir: File? = null,
    httpClient: okhttp3.OkHttpClient? = null,
    var clarifyResolver: (suspend (clarifyId: String, choiceTitle: String) -> Boolean)? = null,
    var markClarifyAwaitingText: (suspend (clarifyId: String) -> Boolean)? = null,
    var approvalResolver: (suspend (sessionKey: String, choice: String) -> Int)? = null,
    var slashConfirmResolver: (suspend (sessionKey: String, confirmId: String, choice: String) -> String?)? = null
) {
    private val policy: WhatsAppPolicy = config.toPolicy(sessionDir = sessionDir)
    private val client: WhatsAppCloudClient = WhatsAppCloudClient(
        phoneNumberId = config.phoneNumberId,
        accessToken = config.accessToken,
        apiVersion = config.apiVersion,
        http = httpClient ?: defaultWhatsAppHttpClient()
    )
    val sender: WhatsAppSender = WhatsAppSender(client, config.toPolicy().cloudOutgoingChunkLimit())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val chatTails = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    @Volatile var state: WhatsAppConnectionState = WhatsAppConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    /** Wamid dedup — FIFO, asal 5000. */
    private val seenWamids = LinkedHashMap<String, Boolean>()
    private var duplicateCount = 0
    private var acceptedCount = 0
    private var rejectedSignatureCount = 0

    /** Per-chat aakhri inbound wamid — typing/read receipt ke liye. */
    private val lastInboundWamidByChat = LinkedHashMap<String, String>()

    /** Interactive-button state — tap par pop hoti hai. */
    private val clarifyState = LinkedHashMap<String, String>()
    private val execApprovalState = LinkedHashMap<String, String>()
    private val slashConfirmState = LinkedHashMap<String, String>()

    /** Apne bheje hue messages ka index (quote resolve ke liye). */
    val sentIndex = WhatsAppSentIndex()

    private fun setFatal(code: String, message: String, retryable: Boolean) {
        fatalError = "$code: $message"
        if (!retryable) state = WhatsAppConnectionState.FATAL
        Log.e("WhatsAppCloudAdapter", "Fatal [$code]: ${client.redact(message)}")
    }

    // -- Connection -------------------------------------------------------

    /**
     * Asal `connect()` — phone_number_id + access_token LAZMI hain
     * (bina inke fatal). Webhook server yahan bind nahi hota
     * (Android par public endpoint nahi); `handleWebhook` entry
     * point gateway route se chalta hai. Verify token / app secret
     * na ho toh warning (handshake / inbound tab tak fail hoga).
     */
    suspend fun connect(isReconnect: Boolean = false): Boolean {
        state = WhatsAppConnectionState.CONNECTING
        if (config.phoneNumberId.isBlank() || config.accessToken.isBlank()) {
            setFatal(
                "whatsapp_cloud_unconfigured",
                "WHATSAPP_CLOUD_PHONE_NUMBER_ID and WHATSAPP_CLOUD_ACCESS_TOKEN are required.",
                retryable = false
            )
            return false
        }
        if (config.verifyToken.isBlank()) {
            Log.w("WhatsAppCloudAdapter", "WHATSAPP_CLOUD_VERIFY_TOKEN is not set — GET subscription handshake will fail until it is.")
        }
        if (config.appSecret.isBlank()) {
            Log.w("WhatsAppCloudAdapter", "WHATSAPP_CLOUD_APP_SECRET is not set — incoming webhook POSTs will be refused with 503.")
        }
        state = WhatsAppConnectionState.CONNECTED
        Log.w("WhatsAppCloudAdapter", "Connected to WhatsApp Cloud (Graph ${config.apiVersion}, phone_id=${config.phoneNumberId})")
        return true
    }

    /** Asal `disconnect()` — client band, state saaf. */
    fun disconnect() {
        state = WhatsAppConnectionState.DISCONNECTED
    }

    /** Scope poora band karo (app band hone par). */
    fun shutdown() {
        disconnect()
        scope.cancel()
    }

    /** Health payload — asal `_handle_health` (gateway route ke liye). */
    fun healthJson(): JsonObject = buildJsonObject {
        put("status", "ok")
        put("platform", "whatsapp_cloud")
        put("phone_number_id", config.phoneNumberId)
        put("webhook_path", config.webhookPath)
        put("verify_token_configured", config.verifyToken.isNotEmpty())
        put("app_secret_configured", config.appSecret.isNotEmpty())
        put("accepted", acceptedCount)
        put("duplicates", duplicateCount)
        put("rejected_signature", rejectedSignatureCount)
    }

    // -- Webhook: verify + inbound ----------------------------------------

    /**
     * Meta subscription handshake — asal `_handle_verify`: mode
     * `subscribe` + verify_token match (constant-time) ho toh
     * `hub.challenge` echo karo. Token set hi nahi ho toh 503
     * (koi bhi token accept karna attacker ko subscribe karne deta).
     * Returns (HTTP status, body).
     */
    fun handleVerify(query: Map<String, String>): Pair<Int, String> {
        if (config.verifyToken.isBlank()) return 503 to "verify_token not configured"
        if (query["hub.mode"] != "subscribe") return 400 to "bad mode"
        val incoming = query["hub.verify_token"].orEmpty().toByteArray(Charsets.UTF_8)
        val expected = config.verifyToken.toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(incoming, expected)) return 403 to "verify_token mismatch"
        val challenge = query["hub.challenge"].orEmpty()
        if (challenge.isEmpty()) return 400 to "missing challenge"
        return 200 to challenge
    }

    /** Asal `_verify_signature` — `sha256=<hex>` HMAC, constant-time. */
    fun verifySignature(rawBody: ByteArray, header: String): Boolean {
        if (config.appSecret.isBlank()) return false
        if (!header.startsWith("sha256=")) return false
        val expectedHex = header.removePrefix("sha256=").trim()
        if (expectedHex.isEmpty()) return false
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(config.appSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val computed = mac.doFinal(rawBody).joinToString("") { "%02x".format(it) }
        return MessageDigest.isEqual(
            computed.lowercase().toByteArray(Charsets.UTF_8),
            expectedHex.lowercase().toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Inbound webhook POST — asal `_handle_webhook`: raw bytes →
     * HMAC verify → JSON → dispatch. Valid request ack hone ke baad
     * hamesha 200 (Meta non-200 par 7 din tak retry karta hai aur
     * agent ka kaam multiply ho jata hai).
     * Returns HTTP status.
     */
    suspend fun handleWebhook(rawBody: ByteArray, signatureHeader: String): Int {
        if (rawBody.size > WHATSAPP_CLOUD_WEBHOOK_MAX_BODY_BYTES) return 413
        if (config.appSecret.isBlank()) {
            Log.e("WhatsAppCloudAdapter", "webhook POST refused: app_secret unset.")
            return 503
        }
        if (!verifySignature(rawBody, signatureHeader)) {
            rejectedSignatureCount++
            Log.w("WhatsAppCloudAdapter", "rejected webhook: invalid X-Hub-Signature-256 (body_len=${rawBody.size})")
            return 401
        }
        val payload = runCatching {
            WhatsAppJson.parseToJsonElement(String(rawBody, Charsets.UTF_8)) as? JsonObject
        }.getOrNull() ?: return 400
        dispatchPayload(payload)
        return 200
    }

    /** Webhook identity — asal `_webhook_identity_matches`. */
    fun webhookIdentityMatches(entryId: String?, metadata: JsonObject?): Boolean {
        val incomingPhoneId = metadata?.get("phone_number_id")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val incomingWabaId = entryId?.trim().orEmpty()
        return incomingPhoneId == config.phoneNumberId &&
            (config.wabaId.isEmpty() || incomingWabaId == config.wabaId)
    }

    /** Wamid dedup — asal `_dedup_wamid`: naya ho toh true. */
    @Synchronized
    fun dedupWamid(wamid: String): Boolean {
        if (wamid.isEmpty()) return true
        if (wamid in seenWamids) {
            duplicateCount++
            return false
        }
        seenWamids[wamid] = true
        while (seenWamids.size > WHATSAPP_WAMID_DEDUP_CACHE_SIZE) {
            seenWamids.entries.firstOrNull()?.let { seenWamids.remove(it.key) } ?: break
        }
        return true
    }

    /**
     * Asal `_dispatch_payload` — `entry[].changes[].value.{messages,
     * contacts, statuses}` chalao. `statuses` (sent/delivered/read)
     * sirf log hote hain — agent receipts nahi khata.
     */
    suspend fun dispatchPayload(payload: JsonObject) {
        if (payload["object"]?.jsonPrimitive?.contentOrNull != "whatsapp_business_account") {
            Log.d("WhatsAppCloudAdapter", "ignoring non-WABA payload")
            return
        }
        val entries = payload["entry"] as? JsonArray ?: return
        for (entryEl in entries) {
            val entry = entryEl as? JsonObject ?: continue
            val changes = entry["changes"] as? JsonArray ?: continue
            for (changeEl in changes) {
                val change = changeEl as? JsonObject ?: continue
                if (change["field"]?.jsonPrimitive?.contentOrNull != "messages") continue
                val value = change["value"] as? JsonObject ?: continue
                val metadata = value["metadata"] as? JsonObject
                if (!webhookIdentityMatches(
                        entry["id"]?.jsonPrimitive?.contentOrNull, metadata
                    )
                ) {
                    val hasMessages = (value["messages"] as? JsonArray)?.isNotEmpty() == true
                    Log.w(
                        "WhatsAppCloudAdapter",
                        "ignoring signed webhook for waba=${entry["id"]} " +
                            "phone_number_id=${metadata?.get("phone_number_id")} (hasMessages=$hasMessages)"
                    )
                    continue
                }
                val contactsByWaid = mutableMapOf<String, String>()
                val contacts = value["contacts"] as? JsonArray ?: JsonArray(emptyList())
                for (contactEl in contacts) {
                    val contact = contactEl as? JsonObject ?: continue
                    val waId = contact["wa_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (waId.isEmpty()) continue
                    val name = contact["profile"]?.jsonObject
                        ?.get("name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    contactsByWaid[waId] = name
                }
                val messages = value["messages"] as? JsonArray ?: JsonArray(emptyList())
                for (msgEl in messages) {
                    val rawMessage = msgEl as? JsonObject ?: continue
                    ingestMessage(rawMessage, contactsByWaid, metadata)
                }
                val statuses = value["statuses"] as? JsonArray ?: JsonArray(emptyList())
                for (statusEl in statuses) {
                    val status = statusEl as? JsonObject ?: continue
                    Log.d(
                        "WhatsAppCloudAdapter",
                        "status ${status["status"]} for ${status["id"]}"
                    )
                }
            }
        }
    }

    /**
     * Asal `_ingest_message` — dedup → event banao → handle. Build
     * ya dispatch ki galti kabhi bahar nahi jaati: wamid pehle se
     * dedup-marked hai, isliye 500 par Meta retry karta aur batch
     * ke saare messages duplicate bankar gir jate.
     */
    private suspend fun ingestMessage(
        rawMessage: JsonObject,
        contactsByWaid: Map<String, String>,
        metadata: JsonObject?
    ) {
        val wamid = rawMessage["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (!dedupWamid(wamid)) {
            Log.d("WhatsAppCloudAdapter", "duplicate wamid $wamid, skipping")
            return
        }
        val event = runCatching {
            buildMessageEventFromCloud(rawMessage, contactsByWaid, metadata)
        }.getOrElse {
            Log.e("WhatsAppCloudAdapter", "failed to build event for wamid $wamid: ${it.message}")
            null
        } ?: return
        acceptedCount++
        runCatching { dispatchToAgent(event) }.onFailure {
            Log.e("WhatsAppCloudAdapter", "handle_message raised for wamid $wamid: ${it.message}")
        }
    }

    // -- Interactive taps ---------------------------------------------------

    /**
     * Asal `_dispatch_interactive_reply` — button tap ko resolver
     * par bhejo. True = claim hua. False (anjaan prefix, koi live
     * state nahi, koi waiter nahi) par caller text dispatch par
     * girta hai (button title se) — stale tap cover hota hai.
     */
    suspend fun dispatchInteractiveReply(rawMessage: JsonObject): Boolean {
        val inner = cloudInteractiveInner(rawMessage) ?: return false
        val buttonId = inner["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val senderId = rawMessage["from"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (buttonId.isEmpty()) return false
        // Tap `_should_process_message` bypass karte hain; strict DM
        // gate dobara check karo — allowlist se nikla sender stale
        // prompt ka jawab na de sake.
        if (senderId.isEmpty() || !policy.isDmAllowed(senderId)) {
            Log.w("WhatsAppCloudAdapter", "Rejected unauthorized interactive tap from ${senderId.ifEmpty { "<unknown>" }} (button_id=$buttonId)")
            return true // claim karo — dobara plain text na bane
        }
        val parts = buttonId.split(":", limit = 3)
        if (parts.size != 3) return false
        return when {
            buttonId.startsWith("cl:") -> handleClarifyTap(senderId, inner, parts)
            buttonId.startsWith("appr:") -> handleApprovalTap(senderId, inner, parts)
            buttonId.startsWith("sc:") -> handleSlashConfirmTap(senderId, inner, parts)
            else -> false // anjaan prefix (plugin adapter ka?) — text dispatch safe default
        }
    }

    /** Asal `_pop_tap_state` — tap wali state pop karo. */
    private fun popTapState(
        state: MutableMap<String, String>,
        key: String,
        choice: String = "",
        valid: Set<String> = emptySet()
    ): String? {
        val sessionKey = state.remove(key)
        if (sessionKey == null) {
            Log.i("WhatsAppCloudAdapter", "tap with no matching state (key=$key) — likely stale")
            return null
        }
        if (valid.isNotEmpty() && choice !in valid) {
            state[key] = sessionKey // pehchan me na aaya choice — prompt live rakho
            return null
        }
        return sessionKey
    }

    private suspend fun replyBestEffort(to: String, text: String) {
        runCatching { sender.send(to, text) }
            .onFailure { Log.e("WhatsAppCloudAdapter", "tap reply failed: ${it.message}") }
    }

    /** Asal `_handle_clarify_tap` — `cl:<id>:<idx|other>`. */
    private suspend fun handleClarifyTap(to: String, inner: JsonObject, parts: List<String>): Boolean {
        val clarifyId = parts[1]
        val choice = parts[2]
        val sessionKey = popTapState(clarifyState, clarifyId) ?: return false
        val resolver = clarifyResolver ?: return false
        if (choice == "other") {
            val flipped = runCatching {
                markClarifyAwaitingText?.invoke(clarifyId) ?: false
            }.getOrElse {
                Log.e("WhatsAppCloudAdapter", "mark_awaiting_text failed for $clarifyId: ${it.message}")
                false
            }
            if (!flipped) {
                Log.i("WhatsAppCloudAdapter", "clarify 'Other' tap but entry missing (clarify_id=$clarifyId); falling back to text")
                return false
            }
            // Aage ke tap ke liye mapping live rakho.
            clarifyState[clarifyId] = sessionKey
            replyBestEffort(to, WHATSAPP_CLARIFY_TYPE_ANSWER)
            return true
        }
        val idx = choice.toIntOrNull()
        if (idx == null) {
            Log.w("WhatsAppCloudAdapter", "clarify tap had non-int choice: $choice")
            clarifyState[clarifyId] = sessionKey // follow-up text ab bhi resolve kar sakta hai
            return false
        }
        val title = inner["title"]?.jsonPrimitive?.contentOrNull ?: (idx + 1).toString()
        val resolved = runCatching { resolver.invoke(clarifyId, title) }.getOrDefault(false)
        if (!resolved) {
            Log.i("WhatsAppCloudAdapter", "clarify resolver reported no waiter (clarify_id=$clarifyId) — falling back to text")
            return false
        }
        return true
    }

    /** Asal `_handle_approval_tap` — `appr:<id>:approve|deny`. */
    private suspend fun handleApprovalTap(to: String, inner: JsonObject, parts: List<String>): Boolean {
        val approvalId = parts[1]
        val choice = parts[2]
        val sessionKey = popTapState(
            execApprovalState, approvalId, choice, setOf("approve", "deny")
        ) ?: return false
        val resolver = approvalResolver ?: return false
        val count = runCatching { resolver.invoke(sessionKey, choice) }.getOrDefault(0)
        // Wait khatm hone ke baad ka tap (count == 0) approval claim
        // nahi kar sakta: command pehle se fail-closed deny ho chuka.
        val confirmText = if (count > 0) {
            if (choice == "approve") WHATSAPP_APPROVED_TEXT else WHATSAPP_DENIED_TEXT
        } else {
            Log.i("WhatsAppCloudAdapter", "approval resolver reported no waiter (session_key=$sessionKey) — likely already resolved")
            WHATSAPP_APPROVAL_EXPIRED_TEXT
        }
        replyBestEffort(to, confirmText)
        return true
    }

    /** Asal `_handle_slash_confirm_tap` — `sc:<once|always|cancel>:<id>`. */
    private suspend fun handleSlashConfirmTap(to: String, inner: JsonObject, parts: List<String>): Boolean {
        val choice = parts[1]
        val confirmId = parts[2]
        val sessionKey = popTapState(
            slashConfirmState, confirmId, choice, setOf("once", "always", "cancel")
        ) ?: return false
        val resolver = slashConfirmResolver ?: return false
        val resultText = runCatching {
            resolver.invoke(sessionKey, confirmId, choice)
        }.getOrElse {
            Log.e("WhatsAppCloudAdapter", "slash_confirm.resolve failed: ${it.message}")
            return true // tap claim hi rahega; text banane se koi fayda nahi
        }
        if (!resultText.isNullOrEmpty()) replyBestEffort(to, resultText)
        return true
    }

    // -- Inbound media ------------------------------------------------------

    /**
     * Asal `_download_media_to_cache` — do-step Graph download:
     * `GET /<media_id>` → signed temp URL (~5 min) → bytes.
     * Media id sirf `[A-Za-z0-9._-]+` ho sakta hai (hostile payload
     * se path traversal na ho). `(local_path, mime)` ya `(null, null)`.
     */
    suspend fun downloadInboundMedia(
        mediaId: String,
        extHint: String? = null
    ): Pair<String?, String?> {
        val cleanId = mediaId.trim()
        if (!Regex("^[A-Za-z0-9._-]+$").matches(cleanId)) {
            Log.w("WhatsAppCloudAdapter", "refusing malformed media id ${cleanId.take(64)}")
            return null to null
        }
        val dir = mediaCacheDir ?: return null to null
        val metaResult = client.getAbsolute(
            "https://$WHATSAPP_GRAPH_API_HOST/${config.apiVersion}/$cleanId"
        )
        val meta = (metaResult as? WhatsAppGraphResult.Ok)?.body ?: return null to null
        val tempUrl = meta["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val mime = meta["mime_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (tempUrl.isEmpty()) return null to null
        val ext = extHint ?: extForWhatsappMime(mime)
        val dest = File(dir, "$cleanId$ext")
        if (dest.exists()) return dest.absolutePath to mime.ifEmpty { null }
        dir.mkdirs()
        val ok = client.downloadMediaBytes(tempUrl, dest)
        if (!ok) return null to null
        return dest.absolutePath to mime.ifEmpty { null }
    }

    /**
     * Asal `_collect_inbound_media` — media id se download karo;
     * `(media_urls, media_types, body)`.
     */
    private suspend fun collectInboundMedia(
        kind: String,
        rawMessage: JsonObject,
        body: String
    ): Triple<List<String>, List<String>, String> {
        val ref = cloudMediaRef(rawMessage, kind) ?: return Triple(emptyList(), emptyList(), body)
        val (localPath, dlMime) = downloadInboundMedia(ref.mediaId, extForWhatsappMime(ref.mimeType))
        if (localPath == null) {
            Log.w("WhatsAppCloudAdapter", "failed to download inbound $kind (id=${ref.mediaId}) — agent will see metadata but not the binary")
            return Triple(emptyList(), emptyList(), body)
        }
        Log.i("WhatsAppCloudAdapter", "cached inbound $kind media: $localPath")
        var newBody = body
        if (kind == "document" && ref.fileName?.isNotBlank() == true && newBody.isEmpty()) {
            newBody = "[Document: ${ref.fileName}]"
        }
        return Triple(
            listOf(localPath),
            listOf(dlMime ?: ref.mimeType.ifEmpty { "application/octet-stream" }),
            newBody
        )
    }

    /**
     * Asal `_inject_document_text` — text-readable document (≤100KB)
     * ka content body ke aage jodo; `(body, media_text_inlined)`.
     */
    fun injectDocumentText(mediaPaths: List<String>, body: String): Pair<String, List<Boolean>> {
        val inlined = MutableList(mediaPaths.size) { false }
        var newBody = body
        for ((i, path) in mediaPaths.withIndex()) {
            val file = File(path)
            if (file.extension.lowercase().let { ".$it" } !in WHATSAPP_TEXT_INJECT_EXTS) continue
            try {
                val size = file.length()
                if (size > WHATSAPP_MAX_TEXT_INJECT_BYTES) {
                    Log.i("WhatsAppCloudAdapter", "skipping text injection for $path ($size bytes > $WHATSAPP_MAX_TEXT_INJECT_BYTES)")
                    continue
                }
                val content = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
                val injection = "[Content of ${file.name}]:\n$content"
                newBody = if (newBody.isEmpty()) injection else "$injection\n\n$newBody"
                inlined[i] = true
            } catch (e: Exception) {
                Log.e("WhatsAppCloudAdapter", "failed to read document text: ${e.message}")
            }
        }
        return newBody to inlined
    }

    // -- Inbound event building ----------------------------------------------

    /**
     * Asal `_build_message_event_from_cloud` — Cloud message object
     * ko `WhatsAppInboundEvent` me badlo, ya gating ke baad null.
     */
    suspend fun buildMessageEventFromCloud(
        rawMessage: JsonObject,
        contactsByWaid: Map<String, String>,
        metadata: JsonObject?
    ): WhatsAppInboundEvent? {
        val kind = rawMessage["type"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        // Contentless envelope — koi utterance nahi, khaali turn nahi.
        if (kind in WHATSAPP_CLOUD_CONTENTLESS_KINDS) {
            Log.d("WhatsAppCloudAdapter", "skipping contentless $kind envelope (wamid=${rawMessage["id"]})")
            return null
        }
        // Button tap resolver par PEHLE — resolver waiting agent ko
        // unblock karta hai, isliye naya turn shuru mat karo.
        if (kind == "interactive" && dispatchInteractiveReply(rawMessage)) return null
        var body = extractCloudMessageBody(rawMessage)
        val senderId = rawMessage["from"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val chatId = senderId
        val senderName = contactsByWaid[senderId].orEmpty()
        // DMs only: `chat` field group-shaped payload hai — DM samajh
        // kar mat lo; Cloud adapter group support nahi karta (asal
        // kehta hai: group ke liye Baileys whatsapp adapter use karo).
        if (rawMessage["chat"] != null) {
            Log.w("WhatsAppCloudAdapter", "received group-shaped message — group support is not yet implemented; dropping.")
            return null
        }
        val gateInput = WhatsAppGateInput(
            chatId = chatId, senderId = senderId, isGroup = false, body = body
        )
        if (!policy.shouldProcessMessage(gateInput)) return null
        var mediaPaths: List<String> = emptyList()
        var mediaTypes: List<String> = emptyList()
        var mediaTextInlined: List<Boolean> = emptyList()
        if (kind in WHATSAPP_CLOUD_INBOUND_MEDIA_KINDS) {
            val collected = collectInboundMedia(kind, rawMessage, body)
            mediaPaths = collected.first
            mediaTypes = collected.second
            body = collected.third
            if (kind == "document" && mediaPaths.isNotEmpty()) {
                val injected = injectDocumentText(mediaPaths, body)
                body = injected.first
                mediaTextInlined = injected.second
            }
        }
        // Meta ka `context` sirf quoted id (+ author) deta hai — text
        // aur bytes sent index se resolve karo.
        val context = rawMessage["context"] as? JsonObject
        val replyToId = context?.get("id")?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null }
        val replyToText = replyToId?.let { sentIndex.lookup(chatId, it) }
        val quotedFrom = context?.get("from")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val ourNumber = metadata?.get("display_phone_number")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val replyToIsOwn = replyToId != null && quotedFrom.isNotEmpty() &&
            ourNumber.isNotEmpty() && quotedFrom == ourNumber
        val wamid = rawMessage["id"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null }
        if (wamid != null && chatId.isNotEmpty()) {
            // Gating ke BAAD — filtered message par typing/read leak na ho.
            lastInboundWamidByChat[chatId] = wamid
            while (lastInboundWamidByChat.size > WHATSAPP_INTERACTIVE_STATE_CACHE_SIZE) {
                lastInboundWamidByChat.entries.firstOrNull()
                    ?.let { lastInboundWamidByChat.remove(it.key) } ?: break
            }
            if (body.isNotEmpty()) sentIndex.record(chatId, wamid, body)
            if (kind in WHATSAPP_CLOUD_INBOUND_MEDIA_KINDS && mediaPaths.isNotEmpty()) {
                sentIndex.recordMedia(chatId, wamid, mediaPaths.zip(mediaTypes))
            }
        }
        if (replyToId != null) {
            for ((path, mime) in sentIndex.lookupMedia(chatId, replyToId)) {
                if (path !in mediaPaths) {
                    mediaPaths = mediaPaths + path
                    mediaTypes = mediaTypes + mime
                }
            }
        }
        val timestamp = rawMessage["timestamp"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        return WhatsAppInboundEvent(
            text = body,
            type = whatsappTypeForCloudKind(kind),
            source = WhatsAppSource(
                chatId = chatId,
                chatName = senderName.ifEmpty { chatId },
                chatType = "dm",
                userId = senderId,
                userName = senderName.ifEmpty { null },
                messageId = wamid.orEmpty()
            ),
            messageId = wamid,
            mediaPaths = mediaPaths,
            mediaTypes = mediaTypes,
            mediaTextInlined = mediaTextInlined,
            replyToMessageId = replyToId,
            replyToText = replyToText,
            replyToIsOwnMessage = replyToIsOwn,
            rawMessage = rawMessage,
            timestampSeconds = timestamp
        )
    }

    // -- Dispatch -----------------------------------------------------------

    /**
     * Per-chat FIFO dispatch — Telegram ke `dispatchToAgent` jaisa:
     * chat ke beech concurrent, ek chat ke andar FIFO. Agent ka
     * jawab wapas usi chat me bheja jata hai. Typing bubble pehle
     * (aakhri inbound wamid par read+typing).
     */
    private suspend fun dispatchToAgent(event: WhatsAppInboundEvent) {
        val tail = chatTails.getOrPut(event.source.chatId) { Mutex() }
        tail.withLock {
            val wamid = lastInboundWamidByChat[event.source.chatId]
            runCatching { sender.sendTyping(event.source.chatId, wamid) }
            val reply = runCatching { onMessage(event) }.getOrNull()
            if (reply.isNullOrBlank()) return@withLock
            val result = sender.send(
                chatId = event.source.chatId,
                content = reply,
                replyTo = event.messageId
            )
            if (result.success && result.messageId != null) {
                sentIndex.record(event.source.chatId, result.messageId, reply)
            }
            if (!result.success) {
                Log.w("WhatsAppCloudAdapter", "Jawab bhejna fail (chat ${event.source.chatId}): ${result.error}")
            }
        }
    }

    // -- Outbound helpers (gateway / cron ke liye) --------------------------

    /** Home channel par message — asal `WHATSAPP_HOME_CHANNEL`. */
    suspend fun sendToHomeChannel(content: String): WhatsAppSendResult {
        val home = config.homeChannel ?: return WhatsAppSendResult.failed("no home channel")
        return sender.send(home, content)
    }

    /** Asal `get_chat_info` — koi chat-info endpoint nahi; naam webhook contacts[] se aata hai. */
    fun getChatInfo(chatId: String): Map<String, Any?> =
        mapOf("name" to chatId, "type" to "dm")

    /** Media bhejo — gateway/cron ke liye seedha raasta. */
    suspend fun sendMedia(
        chatId: String,
        kind: String,
        file: File? = null,
        url: String? = null,
        caption: String? = null,
        replyTo: String? = null
    ): WhatsAppSendResult {
        val source = file?.absolutePath ?: url
            ?: return WhatsAppSendResult.failed("no media source")
        val fileName = if (kind == "document") file?.name else null
        return sender.sendMedia(chatId, kind, source, caption, fileName, replyTo)
    }

    /**
     * Voice message — asal `send_voice`: `audio/ogg; codecs=opus`
     * voice bubble banta hai, isliye MP3 ffmpeg se convert hota
     * tha. Android par ffmpeg nahi — MP3 attachment ki tarah
     * bheja jata hai (`audio/mpeg`); OGG/Opus file seedha voice
     * ki tarah jati hai.
     */
    suspend fun sendVoice(chatId: String, audioPath: String, replyTo: String? = null): WhatsAppSendResult {
        val mime = if (audioPath.lowercase().endsWith(".mp3")) "audio/mpeg" else null
        return sender.sendMedia(chatId, "audio", audioPath, null, null, replyTo, mime)
    }

    // -- Interactive prompts (clarify / approval / slash-confirm) ----------

    /** Asal `_button_interactive` — ≤3 quick-reply buttons (id ≤256, title ≤20). */
    private fun buttonInteractive(bodyText: String, vararg buttons: Pair<String, String>): JsonObject =
        buildJsonObject {
            put("type", "button")
            put("body", buildJsonObject { put("text", bodyText) })
            put("action", buildJsonObject {
                put("buttons", kotlinx.serialization.json.buildJsonArray {
                    for ((id, title) in buttons) {
                        add(buildJsonObject {
                            put("type", "reply")
                            put("reply", buildJsonObject {
                                put("id", id)
                                put("title", title)
                            })
                        })
                    }
                })
            })
        }

    /**
     * Asal `send_clarify` — 1–3 choices → buttons, 4+ → list (+
     * "Other" row jo entry ko text-capture mode me daalta hai), 0 →
     * plain text sawal. Button `id` me `cl:<clarify_id>:<idx|other>`.
     * Poora choice text body me hota hai (20-char label cap se
     * option na khoye); label sirf option number hota hai.
     */
    suspend fun sendClarify(
        chatId: String,
        question: String,
        choices: List<String>?,
        clarifyId: String,
        sessionKey: String,
        replyTo: String? = null
    ): WhatsAppSendResult {
        val cleanQuestion = question.trim()
        val cleanChoices = (choices ?: emptyList())
            .map { it.trim() }.filter { it.isNotEmpty() }.take(10)
        if (cleanChoices.isEmpty()) {
            return sender.send(chatId, "❓ $cleanQuestion", replyTo)
        }
        val bodyText = truncateWhatsappInteractiveBody(
            "❓ $cleanQuestion\n\n" + cleanChoices.mapIndexed { i, c -> "${i + 1}. $c" }.joinToString("\n")
        )
        val interactive: JsonObject = if (cleanChoices.size <= 3) {
            buttonInteractive(
                bodyText,
                *(0 until cleanChoices.size).map { idx ->
                    "cl:$clarifyId:$idx" to truncateWhatsappButtonLabel((idx + 1).toString())
                }.toTypedArray()
            )
        } else {
            val rows = cleanChoices.mapIndexed { idx, choiceText ->
                buildJsonObject {
                    put("id", "cl:$clarifyId:$idx")
                    put("title", truncateWhatsappButtonLabel((idx + 1).toString(), 24))
                    put("description", truncateWhatsappButtonLabel(choiceText, 72))
                }
            } + buildJsonObject {
                put("id", "cl:$clarifyId:other")
                put("title", truncateWhatsappButtonLabel(WHATSAPP_CLARIFY_OTHER_TITLE, 24))
                put("description", truncateWhatsappButtonLabel(WHATSAPP_CLARIFY_OTHER_DESCRIPTION, 72))
            }
            buildJsonObject {
                put("type", "list")
                put("body", buildJsonObject { put("text", bodyText) })
                put("action", buildJsonObject {
                    put("button", truncateWhatsappButtonLabel(WHATSAPP_CLARIFY_LIST_BUTTON))
                    put("sections", kotlinx.serialization.json.buildJsonArray {
                        add(buildJsonObject {
                            put("title", WHATSAPP_CLARIFY_LIST_SECTION)
                            put("rows", kotlinx.serialization.json.buildJsonArray {
                                rows.forEach { add(it) }
                            })
                        })
                    })
                })
            }
        }
        val result = sender.sendInteractive(chatId, interactive, replyTo)
        if (result.success) {
            clarifyState[clarifyId] = sessionKey
            while (clarifyState.size > WHATSAPP_INTERACTIVE_STATE_CACHE_SIZE) {
                clarifyState.entries.firstOrNull()?.let { clarifyState.remove(it.key) } ?: break
            }
        }
        return result
    }

    /**
     * Asal `_send_exec_approval_prompt` — Approve / Deny buttons
     * only (3-button cap me session/always tier ki jagah nahi); tap
     * `tools.approval` resolver se sulajhta hai (yahan
     * `approvalResolver`).
     */
    suspend fun sendExecApprovalPrompt(
        chatId: String,
        promptText: String,
        sessionKey: String,
        replyTo: String? = null
    ): WhatsAppSendResult {
        val approvalId = UUID.randomUUID().toString().replace("-", "").take(12)
        val interactive = buttonInteractive(
            truncateWhatsappInteractiveBody(promptText),
            "appr:$approvalId:approve" to truncateWhatsappButtonLabel(WHATSAPP_APPROVE_BUTTON),
            "appr:$approvalId:deny" to truncateWhatsappButtonLabel(WHATSAPP_DENY_BUTTON)
        )
        val result = sender.sendInteractive(chatId, interactive, replyTo)
        if (result.success) {
            execApprovalState[approvalId] = sessionKey
            while (execApprovalState.size > WHATSAPP_INTERACTIVE_STATE_CACHE_SIZE) {
                execApprovalState.entries.firstOrNull()?.let { execApprovalState.remove(it.key) } ?: break
            }
        }
        return result
    }

    /**
     * Asal `send_slash_confirm` — Approve Once / Always / Cancel
     * buttons; `confirm_id` caller deta hai.
     */
    suspend fun sendSlashConfirm(
        chatId: String,
        title: String,
        message: String,
        sessionKey: String,
        confirmId: String,
        replyTo: String? = null
    ): WhatsAppSendResult {
        val interactive = buttonInteractive(
            truncateWhatsappInteractiveBody("*$title*\n\n$message"),
            "sc:once:$confirmId" to truncateWhatsappButtonLabel(WHATSAPP_SLASH_CONFIRM_ONCE),
            "sc:always:$confirmId" to truncateWhatsappButtonLabel(WHATSAPP_SLASH_CONFIRM_ALWAYS),
            "sc:cancel:$confirmId" to truncateWhatsappButtonLabel(WHATSAPP_SLASH_CONFIRM_CANCEL)
        )
        val result = sender.sendInteractive(chatId, interactive, replyTo)
        if (result.success) {
            slashConfirmState[confirmId] = sessionKey
            while (slashConfirmState.size > WHATSAPP_INTERACTIVE_STATE_CACHE_SIZE) {
                slashConfirmState.entries.firstOrNull()?.let { slashConfirmState.remove(it.key) } ?: break
            }
        }
        return result
    }
}

/** Mime → extension — asal `_ext_for_mime` (WhatsApp overrides). */
fun extForWhatsappMime(mime: String): String = when (mime.lowercase().trim()) {
    "audio/ogg", "audio/x-opus+ogg", "audio/opus" -> ".ogg"
    "audio/mp4", "audio/x-m4a" -> ".m4a"
    "image/jpeg" -> ".jpg"
    "image/png" -> ".png"
    "image/webp" -> ".webp"
    "image/gif" -> ".gif"
    "video/mp4" -> ".mp4"
    "video/quicktime" -> ".mov"
    "audio/mpeg" -> ".mp3"
    "audio/wav" -> ".wav"
    "application/pdf" -> ".pdf"
    else -> ".bin"
}
