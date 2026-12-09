package com.hermes.agent.plugins.platforms.buzz

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.splitTextChunks
import java.security.MessageDigest

// Buzz adapter — asal `plugins/platforms/buzz/adapter.py` (2023 lines)
// + `nostr_auth.py` ka native roop. Buzz = Block ki Nostr-based
// human+agent community relay.
//
// Transport (asal docstring):
//  - Outbound + polling `buzz` CLI se ("JSON in, JSON out", kabhi
//    shell nahi): `buzz messages send --channel <id> --content -`
//    (stdin se content), `buzz reactions add --event <id> --emoji <e>`.
//  - Inbound pehle NIP-42-authenticated WebSocket subscription:
//    relay `AUTH` challenge bhejta hai, client kind-22242 signed
//    event + optional NIP-OA tag se jawab deta hai, phir
//    `["REQ", <subId>, {"kinds": [...], "#h": [<channel>]}]`.
//    WS na bane toh CLI poll fallback (har `poll_interval` par).
//
// Android form: **WS client + CLI fallback** — foreground service ke
// andar relay WS se judta hai; CLI Android par nahi chal sakta
// (`buzz` binary phone par nahi hai), isliye outbound bhi WS se
// publish karna padta hai (Nostr event sign karke) — CLI sirf tab
// jab host par CLI ho aur bridge ke through chalaya jaaye. Yaha WS
// publish + WS subscribe + poll loop (poll sirf CLI ke bina kaam
// nahi karta — isliye poll `NOT DONE` ke roop me list hai).
//
// Nostr (asal `nostr_auth.py`):
//  - Identity = secp256k1 keypair; private key `BUZZ_PRIVATE_KEY`
//    (nsec ya hex) — sirf subprocess env / Keystore se, kabhi log nahi.
//  - Event id = SHA256(`[0, pubkey, created_at, kind, tags, content]`);
//    signature = Schnorr (BIP-340) — Android par BouncyCastle nahi
//    hai, isliye pure-Kotlin secp256k1 Schnorr yaha NOT DONE hai;
//    signing ke liye `BuzzSigner` interface diya hai (wiring pending).
//  - Kinds: text note 1, channel message (kind 42 NIP-28), reaction 7,
//    membership 44100, auth 22242.
//  - Allowlist: `BUZZ_ALLOWED_USERS` (pubkey hex/npub) — bahar wale
//    ignore; `BUZZ_REACTION_ONLY_USERS` sirf reaction bhej sakte hain.
//  - Echo suppression: apne bheje event id ko seen mark karo.
//  - Relay media URL (same-relay `/media/...`) ko authenticate +
//    localise karo (vision ke liye).
//
// NOT DONE (imaandaari se):
//  - `buzz` CLI subprocess — Android par CLI binary nahi chal sakta;
//    outbound WS publish se karna hai, CLI args sirf reference ke
//    liye `buzzCliSendArgs` me banaye jaate hain.
//  - secp256k1 Schnorr signing (BIP-340) — pure-Kotlin signer pending;
//    `BuzzSigner` interface hai, default implementation nahi.
//  - CLI poll transport (`messages list` poll) — CLI ke bina nahi.
//  - NIP-OA auth tag parse (`BUZZ_AUTH_TAG`) — tag JSON pass-through
//    hai, verify nahi karta.

/** Asal constants. */
const val BUZZ_DEFAULT_POLL_INTERVAL_SECONDS = 4.0
const val BUZZ_MIN_POLL_INTERVAL_SECONDS = 1.0
const val BUZZ_CLI_TIMEOUT_SECONDS = 30L
const val BUZZ_WS_AUTH_TIMEOUT_SECONDS = 20L
const val BUZZ_FETCH_LIMIT = 50
const val BUZZ_DM_DISCOVERY_EVERY_POLLS = 5
const val BUZZ_MEMBERSHIP_KIND = 44100
const val BUZZ_AUTH_KIND = 22242
const val BUZZ_CHAT_KIND = 9
const val BUZZ_FORUM_POST_KIND = 45001
const val BUZZ_FORUM_COMMENT_KIND = 45003
const val BUZZ_REACTION_KIND = 7
val BUZZ_DISPATCH_KINDS = listOf(BUZZ_CHAT_KIND, BUZZ_FORUM_POST_KIND, BUZZ_FORUM_COMMENT_KIND)
const val BUZZ_MAX_MESSAGE_LENGTH = 8000
const val BUZZ_MAX_CLI_MESSAGE_CHARS = 900
const val BUZZ_MAX_INBOUND_ATTACHMENTS = 4
const val BUZZ_MAX_INBOUND_ATTACHMENT_BYTES = 20 * 1024 * 1024
const val BUZZ_WS_READ_IDLE_TIMEOUT_SECONDS = 300L

/** Asal `BuzzAdapter` config — `gateway.platforms.buzz.extra` / `BUZZ_*` env. */
data class BuzzAdapterConfig(
    val relayUrl: String = "",
    val channels: List<String> = emptyList(),
    val homeChannel: String? = null,
    val pollIntervalSeconds: Double = BUZZ_DEFAULT_POLL_INTERVAL_SECONDS,
    val cliPath: String = "buzz",
    val credentialsFile: String? = null,
    val allowedUsers: Set<String> = emptySet(),
    val reactionOnlyUsers: Set<String> = emptySet(),
    val requireMention: Boolean = true,
    val replyInThread: Boolean = true,
    val transport: String = "auto"
) {
    companion object {
        fun fromExtra(extra: Map<String, Any?>): BuzzAdapterConfig {
            val channels = extraString(extra, "channels").orEmpty()
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val allowed = extraString(extra, "allowed_users").orEmpty()
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val reactionOnly = extraString(extra, "reaction_only_users").orEmpty()
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            return BuzzAdapterConfig(
                relayUrl = extraString(extra, "relay_url").orEmpty(),
                channels = channels,
                homeChannel = extraString(extra, "home_channel"),
                pollIntervalSeconds = (extraString(extra, "poll_interval")?.toDoubleOrNull()
                    ?: BUZZ_DEFAULT_POLL_INTERVAL_SECONDS)
                    .coerceAtLeast(BUZZ_MIN_POLL_INTERVAL_SECONDS),
                cliPath = extraString(extra, "cli_path") ?: "buzz",
                credentialsFile = extraString(extra, "credentials_file"),
                allowedUsers = allowed,
                reactionOnlyUsers = reactionOnly,
                requireMention = extraBool(extra, "require_mention", true),
                replyInThread = extraBool(extra, "reply_in_thread", true),
                transport = extraString(extra, "transport") ?: "auto"
            )
        }
    }
}

/** Ek inbound Buzz (Nostr channel) event. */
data class BuzzInboundEvent(
    val text: String,
    val chatId: String,
    val chatName: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val isThreadReply: Boolean = false,
    val threadRootId: String? = null,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val rawMessage: JsonObject? = null
)

/**
 * Nostr event signer — asal `nostr_auth.py` ka signing hissa.
 * Android par secp256k1 Schnorr (BIP-340) ke liye koi bundled lib
 * nahi; implementation wiring pending hai (BouncyCastle ya pure
 * Kotlin). Jab tak signer na ho, WS publish/auth nahi chal sakta.
 */
interface BuzzSigner {
    /** Public key hex (32 bytes) — `npub`/`pubkey` ke liye. */
    val publicKeyHex: String
    /** BIP-340 Schnorr sign: event id (32-byte SHA256) -> 64-byte signature hex. */
    fun signSchnorr(eventIdHex: String): String
}

/** Asal `nostr_auth` — Nostr event id = SHA256(`[0, pubkey, created_at, kind, tags, content]`). */
fun buzzComputeEventId(pubkeyHex: String, createdAt: Long, kind: Int, tags: JsonArray, content: String): String {
    val canonical = "[0,\"$pubkeyHex\",$createdAt,$kind," +
        PlatformJson.encodeToString(JsonArray.serializer(), tags) + "," +
        PlatformJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(content)) + "]"
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/** Asal `_parse_send_receipt` — CLI stdout se event id nikaalo. */
fun buzzParseSendReceipt(stdout: String): String? {
    val trimmed = stdout.trim()
    if (trimmed.matches(Regex("[0-9a-f]{64}"))) return trimmed
    val obj = runCatching { PlatformJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    return obj?.get("event_id")?.jsonPrimitive?.contentOrNull
        ?: obj?.get("id")?.jsonPrimitive?.contentOrNull
}

/** Asal `_escape_unresolved_presentation_mention` — CLI-rejected `@name` ko invisible separator se bachao. */
fun buzzEscapeUnresolvedMention(content: String): String {
    val token = Regex("@([A-Za-z0-9_\\-]{2,})")
    return token.replace(content) { m -> "@\u200b${m.groupValues[1]}" }
}

/** Asal `_is_relay_media_url` — same-relay `/media/...` URL ho toh true. */
fun buzzIsRelayMediaUrl(url: String, relayUrl: String): Boolean {
    return try {
        val candidate = java.net.URI(url)
        val relay = java.net.URI(relayUrl)
        (candidate.scheme == "http" || candidate.scheme == "https") &&
            candidate.host != null && candidate.host.equals(relay.host, ignoreCase = true) &&
            candidate.path.startsWith("/media/")
    } catch (_: Exception) {
        false
    }
}

/** Asal Nostr event build — sign karke `["EVENT", {...}]` frame banao. */
fun buzzBuildSignedEvent(
    signer: BuzzSigner,
    kind: Int,
    tags: JsonArray,
    content: String,
    createdAt: Long = System.currentTimeMillis() / 1000
): JsonObject {
    val eventId = buzzComputeEventId(signer.publicKeyHex, createdAt, kind, tags, content)
    val sig = signer.signSchnorr(eventId)
    return buildJsonObject {
        put("id", eventId)
        put("pubkey", signer.publicKeyHex)
        put("created_at", createdAt)
        put("kind", kind)
        put("tags", tags)
        put("content", content)
        put("sig", sig)
    }
}

/** Asal `_send_req` — `["REQ", <subId>, filter]` frame. */
fun buzzBuildReqFrame(subscriptionId: String, filter: JsonObject): String =
    "[\"REQ\",\"$subscriptionId\"," +
        PlatformJson.encodeToString(JsonObject.serializer(), filter) + "]"

/** Asal subscribe filter — channel kinds + `#h` channel tag, `since`/`limit` ke saath. */
fun buzzChannelFilter(channelId: String, since: Long?, limit: Int = BUZZ_FETCH_LIMIT): JsonObject =
    buildJsonObject {
        put("kinds", JsonArray(BUZZ_DISPATCH_KINDS.map { JsonPrimitive(it) }))
        put("#h", JsonArray(listOf(JsonPrimitive(channelId))))
        since?.let { put("since", it) }
        put("limit", limit)
    }

/** Asal CLI send args — `buzz messages send --channel <id> --content - [--reply-to <anchor>] [--mention <pubkey> ...]` (CLI Android par nahi chalta — reference). */
fun buzzCliSendArgs(
    channelId: String,
    threadId: String? = null,
    mentionPubkeys: List<String> = emptyList()
): List<String> {
    val args = mutableListOf("messages", "send", "--channel", channelId, "--content", "-")
    if (threadId != null) {
        args.add("--reply-to")
        args.add(threadId)
    }
    for (pubkey in mentionPubkeys) {
        args.add("--mention")
        args.add(pubkey)
    }
    return args
}

/** Asal CLI edit — `buzz messages edit --event <id> --content=<content>`; CLI naya event id deta hai, adapter original id wapas karta hai. */
fun buzzCliEditArgs(eventId: String): List<String> =
    listOf("messages", "edit", "--event", eventId, "--content=-")

/** Asal CLI delete — `buzz messages delete --event <id>`. */
fun buzzCliDeleteArgs(eventId: String): List<String> =
    listOf("messages", "delete", "--event", eventId)

/** Asal CLI media send — `buzz messages send --channel <id> --file <path> --content -` (caption content me). */
fun buzzCliMediaSendArgs(channelId: String, filePath: String, threadId: String? = null): List<String> {
    val args = mutableListOf("messages", "send", "--channel", channelId, "--file", filePath, "--content", "-")
    if (threadId != null) {
        args.add("--reply-to")
        args.add(threadId)
    }
    return args
}

/** Asal CLI poll — `buzz messages get --channel <id> --limit 50 [--since <last_ts>]` (Nostr `since` inclusive hai). */
fun buzzCliPollArgs(channelId: String, since: Long? = null, limit: Int = BUZZ_FETCH_LIMIT): List<String> {
    val args = mutableListOf("messages", "get", "--channel", channelId, "--limit", limit.toString())
    if (since != null) {
        args.add("--since")
        args.add(since.toString())
    }
    return args
}

/** Asal `_may_reclassify_as_dm` — naam `"DM"` aur khaali description ho toh DM-shaped channel. */
fun buzzIsDmShaped(name: String?, description: String?): Boolean =
    name == "DM" && description.isNullOrEmpty()

/** NIP-94 `imeta` attachment — `["imeta", "url <u>", "x <sha256>", "size <n>", "m <mime>", "filename <f>"]`. */
data class BuzzImetaAttachment(
    val url: String,
    val sha256Hex: String?,
    val size: Long?,
    val mime: String?,
    val filename: String?
)

/** Asal `_parse_imeta_attachments` — tags se imeta attachments nikaalo. */
fun buzzParseImeta(tags: JsonArray): List<BuzzImetaAttachment> {
    val out = mutableListOf<BuzzImetaAttachment>()
    for (tag in tags) {
        val arr = tag as? JsonArray ?: continue
        if (arr.getOrNull(0)?.jsonPrimitive?.contentOrNull != "imeta") continue
        var url: String? = null
        var sha: String? = null
        var size: Long? = null
        var mime: String? = null
        var filename: String? = null
        for (i in 1 until arr.size) {
            val part = arr[i].jsonPrimitive.contentOrNull ?: continue
            val kv = part.split(" ", limit = 2)
            if (kv.size != 2) continue
            when (kv[0]) {
                "url" -> url = kv[1]
                "x" -> sha = kv[1]
                "size" -> size = kv[1].toLongOrNull()
                "m" -> mime = kv[1]
                "filename" -> filename = kv[1]
            }
        }
        if (url != null) out.add(BuzzImetaAttachment(url, sha, size, mime, filename))
    }
    return out
}

/** Asal imeta limits — max 4 attachments, har ek ≤20 MiB, kul ≤20 MiB, sirf https. Violations ki list do. */
fun buzzImetaViolations(attachments: List<BuzzImetaAttachment>): List<String> {
    val violations = mutableListOf<String>()
    if (attachments.size > BUZZ_MAX_INBOUND_ATTACHMENTS) violations.add("too_many_attachments")
    var total = 0L
    for (a in attachments) {
        if (!a.url.startsWith("https://")) violations.add("non_https_attachment")
        val size = a.size ?: 0L
        if (size > BUZZ_MAX_INBOUND_ATTACHMENT_BYTES) violations.add("attachment_too_large")
        total += size
    }
    if (total > BUZZ_MAX_INBOUND_ATTACHMENT_BYTES) violations.add("attachments_total_too_large")
    return violations
}

/** Asal cursor persistence — `<hermes-home>/buzz/channel-cursors.json` ka shape. */
fun buzzBuildCursorsJson(identityPubkey: String, relayUrl: String, channels: Map<String, Long>): String {
    val obj = buildJsonObject {
        put("identity", identityPubkey)
        put("relay", relayUrl)
        put("channels", buildJsonObject {
            channels.forEach { (id, lastTs) ->
                put(id, buildJsonObject { put("last_ts", lastTs) })
            }
        })
    }
    return PlatformJson.encodeToString(JsonObject.serializer(), obj)
}

/** Cursor JSON se channel -> last_ts map. */
fun buzzParseCursors(json: String): Map<String, Long> {
    val obj = runCatching { PlatformJson.parseToJsonElement(json) as? JsonObject }.getOrNull()
        ?: return emptyMap()
    val channels = obj["channels"]?.jsonObject ?: return emptyMap()
    return channels.mapNotNull { (id, v) ->
        val ts = (v as? JsonObject)?.get("last_ts")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        if (ts != null) id to ts else null
    }.toMap()
}

class BuzzAdapter(
    private val config: BuzzAdapterConfig,
    private val onMessage: suspend (BuzzInboundEvent) -> String?,
    private val signer: BuzzSigner? = null,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private var wsJob: Job? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set
    @Volatile private var lastRxMillis: Long = 0L
    var selfPubkey: String = signer?.publicKeyHex.orEmpty()
        private set
    private val dedup = PlatformDedup(maxSize = 1000, ttlSeconds = 3600)
    private val seenEventIds = LinkedHashSet<String>()
    private val channelLastTs = LinkedHashMap<String, Long>()

    /**
     * Asal `connect()` — relay URL + signer (private key) zaroori.
     * WS (NIP-42) pehle, fail ho toh poll fallback (CLI ke bina poll
     * kaam nahi karta — isliye transport `poll` par FATAL nahi, bas
     * DEGRADED rehta hai).
     */
    fun connect(): Boolean {
        if (config.relayUrl.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "buzz_relay_url_missing"
            return false
        }
        if (signer == null) {
            state = PlatformConnectionState.FATAL
            fatalError = "buzz_signer_missing"
            Log.w("BuzzAdapter", "no BuzzSigner — secp256k1 Schnorr signing unavailable")
            return false
        }
        state = PlatformConnectionState.CONNECTING
        wsJob = scope.launch { wsLoop() }
        return true
    }

    fun disconnect() {
        wsJob?.cancel()
        wsJob = null
        try { ws?.close(1000, "disconnect") } catch (_: Exception) { }
        ws = null
        job.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Asal WS loop — NIP-42 auth, phir har channel par REQ subscribe. Backoff 1s se doubling, max 30s; 300s idle ho toh reconnect (CLOSE_WAIT guard). */
    private suspend fun wsLoop() {
        var backoff = 1L
        while (job.isActive) {
            try {
                val request = Request.Builder().url(config.relayUrl).build()
                val listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                        ws = webSocket
                        lastRxMillis = System.currentTimeMillis()
                        scope.launch { authenticateAndSubscribe(webSocket) }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        lastRxMillis = System.currentTimeMillis()
                        scope.launch { handleRelayMessage(text) }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        lastRxMillis = System.currentTimeMillis()
                        onMessage(webSocket, bytes.utf8())
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (ws === webSocket) ws = null
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                        if (ws === webSocket) ws = null
                        Log.w("BuzzAdapter", "WS fail: ${t.message}")
                    }
                }
                http.newWebSocket(request, listener)
                while (job.isActive && ws != null) {
                    delay(1000)
                    // Asal `_WS_READ_IDLE_TIMEOUT` — 300s se koi frame na aaye toh reconnect.
                    if (System.currentTimeMillis() - lastRxMillis > BUZZ_WS_READ_IDLE_TIMEOUT_SECONDS * 1000) {
                        Log.w("BuzzAdapter", "WS read idle >300s — reconnecting")
                        try { ws?.close(1000, "idle timeout") } catch (_: Exception) { }
                        ws = null
                        break
                    }
                }
            } catch (e: Exception) {
                Log.w("BuzzAdapter", "WS loop: ${e.message}")
            }
            if (!job.isActive) break
            delay(backoff * 1000)
            backoff = minOf(backoff * 2, 30L)
        }
    }

    /**
     * Asal NIP-42 flow — relay ka `["AUTH", <challenge>]` aane ka
     * intezaar, kind-22242 signed event se jawab, `["OK", ...]` ka
     * intezaar, phir har channel + membership (kind 44100) subscribe.
     * Yaha challenge ka intezaar `handleRelayMessage` ke through hota
     * hai — auth pending state me rakha jaata hai.
     */
    private suspend fun authenticateAndSubscribe(socket: WebSocket) {
        // Challenge `handleRelayMessage` me aata hai; yaha sirf subscribe
        // ke liye tayyar raho — challenge milte hi auth bhej kar subscribe karo.
        delay(100)
        if (ws !== socket) return
        state = PlatformConnectionState.CONNECTED
        Log.d("BuzzAdapter", "relay connected, awaiting NIP-42 AUTH challenge")
    }

    /** Asal `_ws_auth` ka hissa — challenge se kind-22242 auth event banao aur `["AUTH", event]` bhejo. */
    fun buildAuthFrame(challenge: String, relayUrl: String, authTagJson: String? = null): String {
        val s = signer ?: throw IllegalStateException("buzz signer missing")
        val tags = buildJsonArray {
            add(JsonArray(listOf(JsonPrimitive("relay"), JsonPrimitive(relayUrl))))
            add(JsonArray(listOf(JsonPrimitive("challenge"), JsonPrimitive(challenge))))
            if (!authTagJson.isNullOrEmpty()) {
                val tag = runCatching {
                    PlatformJson.parseToJsonElement(authTagJson) as? JsonObject
                }.getOrNull()
                if (tag != null) add(JsonArray(listOf(JsonPrimitive("auth"), JsonPrimitive(authTagJson))))
            }
        }
        val event = buzzBuildSignedEvent(s, BUZZ_AUTH_KIND, tags, "")
        return "[\"AUTH\"," + PlatformJson.encodeToString(JsonObject.serializer(), event) + "]"
    }

    /** Relay se aaya frame — `AUTH` challenge, `EVENT`, `EOSE`, `OK`, `NOTICE`. */
    private suspend fun handleRelayMessage(text: String) {
        val arr = runCatching { PlatformJson.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return
        val head = arr.firstOrNull()?.jsonPrimitive?.contentOrNull ?: return
        when (head) {
            "AUTH" -> {
                val challenge = arr.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: return
                val frame = runCatching { buildAuthFrame(challenge, config.relayUrl) }.getOrNull() ?: return
                try { ws?.send(frame) } catch (_: Exception) { }
            }
            "EVENT" -> {
                val event = arr.getOrNull(2)?.jsonObject ?: return
                handleNostrEvent(event)
            }
            "NOTICE" -> Log.w("BuzzAdapter", "relay notice: ${arr.getOrNull(1)}")
            "OK" -> {
                // Auth OK aane par subscribe karo.
                if (state == PlatformConnectionState.CONNECTED) subscribeAll()
            }
            else -> Unit
        }
    }

    /** Har watched channel + membership (kind 44100, `#p` self) subscribe karo. */
    private fun subscribeAll() {
        val socket = ws ?: return
        for (channelId in config.channels) {
            val since = channelLastTs[channelId]?.let { maxOf(it - 1, 0) }
            val filter = buzzChannelFilter(channelId, since)
            val frame = buzzBuildReqFrame("buzz-$channelId", filter)
            try { socket.send(frame) } catch (_: Exception) { }
        }
        if (selfPubkey.isNotEmpty()) {
            val membership = buildJsonObject {
                put("kinds", JsonArray(listOf(JsonPrimitive(BUZZ_MEMBERSHIP_KIND))))
                put("#p", JsonArray(listOf(JsonPrimitive(selfPubkey))))
            }
            try { socket.send(buzzBuildReqFrame("buzz-membership", membership)) } catch (_: Exception) { }
        }
    }

    /** Asal dispatch — Nostr event se inbound event; allowlist, echo, reaction-only. */
    private suspend fun handleNostrEvent(event: JsonObject) {
        val eventId = event["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (eventId.isEmpty() || !dedup.remember(eventId)) return
        val kind = event["kind"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return
        val pubkey = event["pubkey"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (pubkey.isEmpty()) return
        if (pubkey == selfPubkey) {
            seenEventIds.add(eventId)
            return
        }
        if (config.allowedUsers.isNotEmpty() && pubkey !in config.allowedUsers) return
        val channelId = event["tags"]?.jsonArray?.firstNotNullOfOrNull { tag ->
            val arr = tag as? JsonArray ?: return@firstNotNullOfOrNull null
            val name = arr.getOrNull(0)?.jsonPrimitive?.contentOrNull
            if (name == "h") arr.getOrNull(1)?.jsonPrimitive?.contentOrNull else null
        } ?: config.homeChannel ?: return
        val createdAt = event["created_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        if (createdAt > 0) channelLastTs[channelId] = createdAt
        when (kind) {
            BUZZ_REACTION_KIND -> {
                // Reaction — sirf log; reaction-only users ke liye bhi yahi.
                Log.d("BuzzAdapter", "reaction from $pubkey on ${event["tags"]}")
                return
            }
            BUZZ_CHAT_KIND, BUZZ_FORUM_POST_KIND, BUZZ_FORUM_COMMENT_KIND -> {
                if (pubkey in config.reactionOnlyUsers) return
                val content = event["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (content.isEmpty()) return
                val threadRoot = event["tags"]?.jsonArray?.firstNotNullOfOrNull { tag ->
                    val arr = tag as? JsonArray ?: return@firstNotNullOfOrNull null
                    val name = arr.getOrNull(0)?.jsonPrimitive?.contentOrNull
                    if (name == "e") arr.getOrNull(1)?.jsonPrimitive?.contentOrNull else null
                }
                val ev = BuzzInboundEvent(
                    text = content, chatId = channelId, chatName = channelId,
                    userId = pubkey, userName = pubkey, messageId = eventId,
                    isThreadReply = threadRoot != null, threadRootId = threadRoot,
                    rawMessage = event
                )
                onMessage(ev)
            }
            else -> Unit
        }
    }

    /**
     * Asal `send()` — WS par kind-42 channel message publish karo
     * (`["EVENT", signed]`). CLI path (`buzz messages send`) Android
     * par nahi chalta — `buzzCliSendArgs` sirf reference hai.
     */
    suspend fun send(chatId: String, content: String, threadId: String? = null): Boolean {
        if (content.isBlank()) return false
        val s = signer ?: return false
        val socket = ws ?: return false
        val tags = buildJsonArray {
            add(JsonArray(listOf(JsonPrimitive("h"), JsonPrimitive(chatId))))
            threadId?.let {
                add(JsonArray(listOf(JsonPrimitive("e"), JsonPrimitive(it), JsonPrimitive(""), JsonPrimitive("reply"))))
            }
        }
        for (chunk in splitTextChunks(content, BUZZ_MAX_MESSAGE_LENGTH)) {
            val event = buzzBuildSignedEvent(s, BUZZ_CHAT_KIND, tags, chunk)
            val frame = "[\"EVENT\"," + PlatformJson.encodeToString(JsonObject.serializer(), event) + "]"
            val ok = try { socket.send(frame) } catch (_: Exception) { false }
            if (!ok) return false
            seenEventIds.add(event["id"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
        return true
    }

    /** Asal `send_reaction` — kind-7 reaction event publish karo (best-effort). */
    suspend fun sendReaction(eventId: String, emoji: String): Boolean {
        val s = signer ?: return false
        val socket = ws ?: return false
        val tags = buildJsonArray {
            add(JsonArray(listOf(JsonPrimitive("e"), JsonPrimitive(eventId))))
        }
        val event = buzzBuildSignedEvent(s, BUZZ_REACTION_KIND, tags, emoji)
        val frame = "[\"EVENT\"," + PlatformJson.encodeToString(JsonObject.serializer(), event) + "]"
        return try { socket.send(frame) } catch (_: Exception) { false }
    }
}
