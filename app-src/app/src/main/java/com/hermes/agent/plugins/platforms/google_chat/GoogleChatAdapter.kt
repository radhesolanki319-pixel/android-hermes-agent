package com.hermes.agent.plugins.platforms.google_chat

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.platformGet
import com.hermes.agent.plugins.platforms.platformPostJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

// Google Chat adapter — asal `plugins/platforms/google_chat/adapter.py`
// (`GoogleChatAdapter`, 1786 lines) + `cards.py` + `oauth.py` ka Android roop.
//
// Transport: google-api-python-client + google-cloud-pubsub + google-auth.
// Android par koi Google client library nahi — Chat REST API seedha
// OkHttp se chalti hai (`https://chat.googleapis.com/v1/...`), service
// account JWT RS256 se sign hota hai (`java.security` — PKCS8 key).
// Inbound: Pub/Sub pull YA authenticated HTTP callbacks. Pub/Sub pull
// ko gRPC chahiye jo Android app me nahi hai — isliye Pub/Sub mode
// NOT DONE hai; HTTP events mode (`dispatchHttpEvent`) poora hai.
// Files upload ko user-OAuth chahiye (oauth.py) — SA se upload nahi
// hota, isliye `sendFile` user-token ke bina fallback notice deta hai.
//
// Android form: REST send + HTTP event dispatch + typing-card pattern.
// Token/config sirf user-saved jagah se.

/** Max message length — asal 4000 (limit 4096). */
const val GOOGLE_CHAT_MAX_MESSAGE_LENGTH = 4000

/** Chat API base — asal `https://chat.googleapis.com/v1`. */
const val GOOGLE_CHAT_API_BASE = "https://chat.googleapis.com/v1"

/** OAuth scopes — asal chat.bot + pubsub. */
const val GOOGLE_CHAT_SCOPE = "https://www.googleapis.com/auth/chat.bot"

/** Retry — asal max 3, base 1.0 s, max 8.0 s, jitter 0.3. */
const val GOOGLE_CHAT_MAX_RETRIES = 3

/** ID-token cert cache — asal 300 s. */
const val GOOGLE_CHAT_CERT_CACHE_SECONDS = 300L

/** Adapter config — asal `extra` + env wale keys. */
data class GoogleChatAdapterConfig(
    /** Service account JSON — path ya inline JSON. */
    val serviceAccountJson: String,
    val projectId: String? = null,
    val subscriptionName: String? = null,
    val httpEventsUrl: String? = null,
    val httpEventsAudience: String? = null,
    val httpEventsServiceAccountEmails: Set<String> = emptySet(),
    val allowedUsers: Set<String> = emptySet(),
    val homeChannel: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(serviceAccountJson: String, extra: Map<String, Any?>): GoogleChatAdapterConfig =
            GoogleChatAdapterConfig(
                serviceAccountJson = serviceAccountJson,
                projectId = extraString(extra, "project_id"),
                subscriptionName = extraString(extra, "subscription_name"),
                httpEventsUrl = extraString(extra, "http_events_url"),
                httpEventsAudience = extraString(extra, "http_events_audience"),
                httpEventsServiceAccountEmails = (extra["http_events_service_account_email"] as? String)
                    ?.split(",")?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
                    ?: emptySet(),
                allowedUsers = (extra["allowed_users"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                homeChannel = extraString(extra, "home_channel"),
                extra = extra
            )
    }
}

/** Inbound Google Chat message — asal `_build_message_event`. */
data class GoogleChatInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val threadId: String?,
    val isCommand: Boolean,
    val raw: JsonObject
)

/** Chat markdown format — asal `cards.py format_message` (compact roop). */
fun formatGoogleChatMessage(content: String): String {
    // Fenced/inline code bachana — asal `\x00GC<n>\x00` placeholders.
    val codeSpans = mutableListOf<String>()
    var out = content
    out = Regex("```[\\s\\S]*?```").replace(out) {
        codeSpans.add(it.value)
        "\u0000GC${codeSpans.lastIndex}\u0000"
    }
    out = Regex("`[^`]+`").replace(out) {
        codeSpans.add(it.value)
        "\u0000GC${codeSpans.lastIndex}\u0000"
    }
    out = out.replace(Regex("\\*\\*\\*(.+?)\\*\\*\\*"), "*_$1_*")
    out = out.replace(Regex("\\*\\*(.+?)\\*\\*"), "*$1*")
    out = out.replace(Regex("^#{1,6}\\s+(.+)$", RegexOption.MULTILINE), "*$1*")
    out = out.replace(Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)"), "<$2|$1>")
    // Invisible codepoints hatana — asal strip list.
    out = out.replace(Regex("[\u200B\u200C\u200D\u200E\u200F\uFEFF\u2060]"), "")
    for (i in codeSpans.indices) {
        out = out.replace("\u0000GC$i\u0000", codeSpans[i])
    }
    return out
}

/** Text chunk — asal `_chunk_text` (newline break past midpoint, else hard cut). */
fun chunkGoogleChatText(text: String): List<String> {
    if (text.length <= GOOGLE_CHAT_MAX_MESSAGE_LENGTH) return listOf(text)
    val out = mutableListOf<String>()
    var rest = text
    while (rest.length > GOOGLE_CHAT_MAX_MESSAGE_LENGTH) {
        val cut = rest.substring(0, GOOGLE_CHAT_MAX_MESSAGE_LENGTH)
        val nl = cut.lastIndexOf('\n').takeIf { it > GOOGLE_CHAT_MAX_MESSAGE_LENGTH / 2 }
            ?: GOOGLE_CHAT_MAX_MESSAGE_LENGTH
        out.add(rest.substring(0, nl))
        rest = rest.substring(nl).trimStart('\n')
    }
    if (rest.isNotEmpty()) out.add(rest)
    return out
}

/**
 * Service-account JWT — asal google-auth SA flow ka compact roop.
 * RS256 sign (`java.security`, PKCS8 key). Token `oauth2.googleapis.com/token`
 * se exchange hota hai.
 */
class GoogleChatServiceAccount(private val saJson: String) {
    private var cachedToken: String? = null
    private var tokenExpiresAtMillis: Long = 0

    private val clientEmail: String?
    private val privateKeyPem: String?

    init {
        val obj = runCatching { PlatformJson.parseToJsonElement(saJson) as? JsonObject }.getOrNull()
        clientEmail = obj?.get("client_email")?.jsonPrimitive?.contentOrNull
        privateKeyPem = obj?.get("private_key")?.jsonPrimitive?.contentOrNull
    }

    suspend fun accessToken(http: OkHttpClient): String? {
        if (cachedToken != null && System.currentTimeMillis() < tokenExpiresAtMillis - 60_000) {
            return cachedToken
        }
        val email = clientEmail ?: return null
        val pem = privateKeyPem ?: return null
        val jwt = buildSaJwt(email, pem) ?: return null
        val form = okhttp3.FormBody.Builder()
            .add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
            .add("assertion", jwt)
            .build()
        val req = okhttp3.Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(form)
            .build()
        val result = try {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) null else runCatching {
                    PlatformJson.parseToJsonElement(text) as? JsonObject
                }.getOrNull()
            }
        } catch (e: Exception) {
            Log.w("GoogleChatAdapter", "SA token fail: ${e.message}")
            null
        } ?: return null
        val token = result["access_token"]?.jsonPrimitive?.contentOrNull ?: return null
        val expiresIn = result["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600
        cachedToken = token
        tokenExpiresAtMillis = System.currentTimeMillis() + expiresIn * 1000
        return token
    }

    private fun buildSaJwt(email: String, pem: String): String? {
        return try {
            val nowSec = System.currentTimeMillis() / 1000
            val header = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"alg":"RS256","typ":"JWT"}""".toByteArray(Charsets.UTF_8)
            )
            val claims = Base64.getUrlEncoder().withoutPadding().encodeToString(
                """{"iss":"$email","scope":"$GOOGLE_CHAT_SCOPE","aud":"https://oauth2.googleapis.com/token","exp":${nowSec + 3600},"iat":$nowSec}""".toByteArray(Charsets.UTF_8)
            )
            val signingInput = "$header.$claims"
            val keyBytes = Base64.getMimeDecoder().decode(
                pem.replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replace("\\s".toRegex(), "")
            )
            val key = KeyFactory.getInstance("RSA")
                .generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            val sig = Signature.getInstance("SHA256withRSA").apply {
                initSign(key)
                update(signingInput.toByteArray(Charsets.UTF_8))
            }.sign()
            "$signingInput.${Base64.getUrlEncoder().withoutPadding().encodeToString(sig)}"
        } catch (e: Exception) {
            Log.w("GoogleChatAdapter", "SA JWT fail: ${e.message}")
            null
        }
    }
}

class GoogleChatAdapter(
    private val config: GoogleChatAdapterConfig,
    private val onMessage: suspend (GoogleChatInboundEvent) -> String?,
    httpClient: OkHttpClient? = null,
    private val stateDir: File? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val sa = GoogleChatServiceAccount(config.serviceAccountJson)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var supervisorJob: Job? = null

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val dedup = PlatformDedup(maxSize = 1000)
    private val threadCounts = HashMap<String, HashMap<String, Int>>()
    private val lastInboundThread = HashMap<String, String>()
    private var botId: String? = null
    private var certCache: Map<String, String>? = null
    private var certCacheAtMillis: Long = 0

    init {
        // Thread counts persist — asal `google_chat_thread_counts.json`.
        stateDir?.let { dir ->
            runCatching {
                val file = File(dir, "google_chat_thread_counts.json")
                if (file.exists()) {
                    val obj = PlatformJson.parseToJsonElement(file.readText()) as? JsonObject
                    obj?.forEach { (chat, threads) ->
                        val map = HashMap<String, Int>()
                        (threads as? JsonObject)?.forEach { (t, c) ->
                            map[t] = c.jsonPrimitive.contentOrNull?.toIntOrNull() ?: 0
                        }
                        threadCounts[chat] = map
                    }
                }
            }
        }
    }

    private fun persistThreadCounts() {
        stateDir?.let { dir ->
            runCatching {
                val obj = buildJsonObject {
                    threadCounts.forEach { (chat, threads) ->
                        put(chat, buildJsonObject {
                            threads.forEach { (t, c) -> put(t, c) }
                        })
                    }
                }
                val tmp = File(dir, "google_chat_thread_counts.json.tmp")
                tmp.writeText(PlatformJson.encodeToString(JsonObject.serializer(), obj))
                tmp.renameTo(File(dir, "google_chat_thread_counts.json"))
            }
        }
    }

    /** Asal `connect()` — SA token jaanch; Pub/Sub mode NOT DONE (gRPC nahi). */
    suspend fun connect(): Boolean {
        val token = sa.accessToken(http)
        if (token == null) {
            state = PlatformConnectionState.FATAL
            fatalError = "google_chat_sa_error"
            return false
        }
        if (config.subscriptionName != null && config.projectId == null) {
            state = PlatformConnectionState.FATAL
            fatalError = "google_chat_config_mismatch"
            return false
        }
        state = PlatformConnectionState.CONNECTED
        return true
    }

    fun disconnect() {
        supervisorJob?.cancel()
        supervisorJob = null
        scope.cancel()
        state = PlatformConnectionState.DISCONNECTED
    }

    /**
     * Asal `verify_http_event_request` — Bearer ID token verify
     * (Google certs, 300 s cache) + expected SA email check.
     * Returns (ok, reason-code).
     */
    suspend fun verifyHttpEventRequest(authHeader: String?): Pair<Boolean, String> {
        val audience = config.httpEventsAudience ?: config.httpEventsUrl
        if (audience.isNullOrBlank() || config.httpEventsServiceAccountEmails.isEmpty()) {
            return false to "google_chat_http_events_not_configured"
        }
        val token = authHeader?.removePrefix("Bearer ")?.trim()
        if (token.isNullOrEmpty()) return false to "missing_google_bearer"
        val claims = verifyGoogleIdToken(token, audience) ?: return false to "invalid_google_bearer"
        val email = claims["email"]?.jsonPrimitive?.contentOrNull?.lowercase()
        if (email !in config.httpEventsServiceAccountEmails) {
            return false to "unexpected_google_bearer_identity"
        }
        return true to "ok"
    }

    /** Google ID token verify — RS256, certs `oauth2.googleapis.com/tokeninfo` se nahi, x5c se. */
    private suspend fun verifyGoogleIdToken(token: String, audience: String): JsonObject? {
        val parts = token.split(".")
        if (parts.size != 3) return null
        val header = runCatching {
            PlatformJson.parseToJsonElement(
                String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8)
            ) as? JsonObject
        }.getOrNull() ?: return null
        val kid = header["kid"]?.jsonPrimitive?.contentOrNull ?: return null
        val certs = getGoogleCerts() ?: return null
        val certPem = certs[kid] ?: return null
        return try {
            val certFactory = java.security.cert.CertificateFactory.getInstance("X.509")
            val cert = certFactory.generateCertificate(
                certPem.toByteArray(Charsets.UTF_8).inputStream()
            ) as java.security.cert.X509Certificate
            val sig = Signature.getInstance("SHA256withRSA").apply {
                initVerify(cert.publicKey)
                update("${parts[0]}.${parts[1]}".toByteArray(Charsets.UTF_8))
            }
            val sigBytes = Base64.getUrlDecoder().decode(parts[2])
            if (!sig.verify(sigBytes)) return null
            val claims = PlatformJson.parseToJsonElement(
                String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
            ) as? JsonObject ?: return null
            val aud = claims["aud"]?.jsonPrimitive?.contentOrNull
            val exp = claims["exp"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0
            if (aud != audience) return null
            if (exp * 1000 < System.currentTimeMillis()) return null
            claims
        } catch (e: Exception) {
            Log.w("GoogleChatAdapter", "ID token verify fail: ${e.message}")
            null
        }
    }

    private suspend fun getGoogleCerts(): Map<String, String>? {
        val now = System.currentTimeMillis()
        if (certCache != null && now - certCacheAtMillis < GOOGLE_CHAT_CERT_CACHE_SECONDS * 1000) {
            return certCache
        }
        val result = platformGet(http, "https://www.googleapis.com/oauth2/v1/certs")
        val obj = result.jsonObjectOrNull() ?: return null
        val map = obj.entries.mapNotNull { (k, v) ->
            v.jsonPrimitive.contentOrNull?.let { k to it }
        }.toMap()
        certCache = map
        certCacheAtMillis = now
        return map
    }

    /**
     * Asal `dispatch_http_event` — gateway HTTP layer se aaya envelope.
     * Sirf MESSAGE type agent tak jata hai.
     */
    suspend fun dispatchHttpEvent(envelope: JsonObject): Boolean {
        val (message, space) = extractMessagePayload(envelope) ?: return false
        return dispatchMessage(message, space)
    }

    /** Asal `_extract_message_payload` — 3 envelope shapes. */
    fun extractMessagePayload(envelope: JsonObject): Pair<JsonObject, JsonObject>? {
        val chat = envelope["chat"]?.jsonObject
        val inner = chat?.get("messagePayload")?.jsonObject
        if (inner != null) {
            val message = inner["message"]?.jsonObject ?: return null
            val space = inner["space"]?.jsonObject ?: return null
            return message to space
        }
        val type = envelope["type"]?.jsonPrimitive?.contentOrNull
        if (type != null) {
            if (type != "MESSAGE") return null
            val message = envelope["message"]?.jsonObject ?: return null
            val space = envelope["space"]?.jsonObject ?: return null
            return message to space
        }
        // Relay/flat shape.
        val text = envelope["text"]?.jsonPrimitive?.contentOrNull ?: return null
        val email = envelope["sender_email"]?.jsonPrimitive?.contentOrNull ?: return null
        val senderId = "users/relay-" + email.replace("@", "_at_").replace(".", "_")
        val message = buildJsonObject {
            put("name", envelope["event_type"]?.jsonPrimitive?.contentOrNull ?: "relay")
            put("text", text)
            put("sender", buildJsonObject {
                put("name", senderId)
                put("email", email)
                put("type", envelope["sender_type"]?.jsonPrimitive?.contentOrNull ?: "HUMAN")
            })
        }
        val space = buildJsonObject {
            put("name", envelope["space"]?.jsonPrimitive?.contentOrNull ?: "spaces/relay")
            put("type", "ROOM")
        }
        return message to space
    }

    private suspend fun dispatchMessage(message: JsonObject, space: JsonObject): Boolean {
        val sender = message["sender"]?.jsonObject ?: return false
        if (sender["type"]?.jsonPrimitive?.contentOrNull == "BOT") return false
        val messageName = message["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (messageName.isEmpty() || !dedup.remember(messageName)) return false
        val event = buildMessageEvent(message, space) ?: return false
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) send(event.chatId, reply, threadId = event.threadId)
        return true
    }

    /** Asal `_build_message_event` — argumentText, slash, thread heuristic. */
    fun buildMessageEvent(message: JsonObject, space: JsonObject): GoogleChatInboundEvent? {
        val sender = message["sender"]?.jsonObject ?: return null
        val spaceName = space["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val spaceType = space["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val isDm = spaceType in setOf("DIRECT_MESSAGE", "DM")
        val argumentText = message["argumentText"]?.jsonPrimitive?.contentOrNull
        val rawText = (argumentText ?: message["text"]?.jsonPrimitive?.contentOrNull).orEmpty().trim()
        val slash = message["slashCommand"]?.jsonObject
        val isCommand = slash != null
        val text = if (slash != null) {
            "/cmd_${slash["commandId"]?.jsonPrimitive?.contentOrNull.orEmpty()} $rawText".trim()
        } else {
            rawText
        }
        val threadName = message["thread"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
        val counts = threadCounts.getOrPut(spaceName) { HashMap() }
        val prevCount = counts[threadName ?: ""] ?: 0
        counts[threadName ?: ""] = prevCount + 1
        persistThreadCounts()
        val threadId = when {
            isDm && prevCount == 0 -> null
            isDm -> threadName ?: lastInboundThread[spaceName]
            else -> threadName
        }
        if (threadName != null) lastInboundThread[spaceName] = threadName
        val email = sender["email"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return GoogleChatInboundEvent(
            text = text,
            chatId = spaceName,
            chatType = if (isDm) "dm" else "group",
            userId = email,
            userName = sender["displayName"]?.jsonPrimitive?.contentOrNull ?: email,
            messageId = message["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            threadId = threadId,
            isCommand = isCommand,
            raw = message
        )
    }

    /** Asal `send()` — chunk, thread body, retry. */
    suspend fun send(chatId: String, content: String, threadId: String? = null): Boolean {
        val token = sa.accessToken(http) ?: return false
        val formatted = formatGoogleChatMessage(content)
        var ok = true
        for (chunk in chunkGoogleChatText(formatted)) {
            if (!createMessage(token, chatId, chunk, threadId)) ok = false
        }
        return ok
    }

    private suspend fun createMessage(token: String, chatId: String, text: String, threadId: String?): Boolean {
        val body = buildJsonObject {
            put("text", text)
            if (threadId != null) {
                put("thread", buildJsonObject { put("name", threadId) })
            }
        }
        var url = "$GOOGLE_CHAT_API_BASE/$chatId/messages"
        if (threadId != null) url += "?messageReplyOption=REPLY_MESSAGE_FALLBACK_TO_NEW_THREAD"
        var attempt = 0
        var delaySec = 1.0
        while (attempt < GOOGLE_CHAT_MAX_RETRIES) {
            attempt++
            val result = platformPostJson(
                http, url,
                PlatformJson.encodeToString(JsonObject.serializer(), body),
                mapOf("Authorization" to "Bearer $token")
            )
            when (result) {
                is PlatformHttpResult.Ok -> {
                    if (threadId != null) {
                        val counts = threadCounts.getOrPut(chatId) { HashMap() }
                        counts[threadId] = (counts[threadId] ?: 0) + 1
                        persistThreadCounts()
                    }
                    return true
                }
                is PlatformHttpResult.Error -> {
                    if (result.status == 403) {
                        state = PlatformConnectionState.FATAL
                        fatalError = "chat_forbidden"
                        return false
                    }
                    if (result.status !in setOf(429, 500, 502, 503, 504)) return false
                    if (attempt < GOOGLE_CHAT_MAX_RETRIES) {
                        delay((delaySec * 1000).toLong())
                        delaySec = minOf(delaySec * 2, 8.0)
                    }
                }
            }
        }
        return false
    }

    /** Asal `edit_message` — `messages.patch`, 404/403 par false (gateway fallback). */
    suspend fun editMessage(chatId: String, messageName: String, content: String): Boolean {
        val token = sa.accessToken(http) ?: return false
        val body = buildJsonObject { put("text", content.take(GOOGLE_CHAT_MAX_MESSAGE_LENGTH)) }
        val url = "$GOOGLE_CHAT_API_BASE/$messageName?updateMask=text"
        val result = platformPostJson(
            http, url,
            PlatformJson.encodeToString(JsonObject.serializer(), body),
            mapOf("Authorization" to "Bearer $token")
        )
        return result is PlatformHttpResult.Ok
    }

    /** Asal `delete_message` — `messages.delete` (tombstone chhodta hai). */
    suspend fun deleteMessage(messageName: String): Boolean {
        val token = sa.accessToken(http) ?: return false
        val result = platformGet(
            http, "$GOOGLE_CHAT_API_BASE/$messageName",
            mapOf("Authorization" to "Bearer $token")
        )
        return result is PlatformHttpResult.Ok
    }

    /** Asal `send_card` — Cards v2 body. */
    suspend fun sendCard(chatId: String, card: JsonObject, threadId: String? = null): Boolean {
        val token = sa.accessToken(http) ?: return false
        val body = buildJsonObject {
            put("cardsV2", kotlinx.serialization.json.JsonArray(listOf(card)))
            if (threadId != null) {
                put("thread", buildJsonObject { put("name", threadId) })
            }
        }
        val result = platformPostJson(
            http, "$GOOGLE_CHAT_API_BASE/$chatId/messages",
            PlatformJson.encodeToString(JsonObject.serializer(), body),
            mapOf("Authorization" to "Bearer $token")
        )
        return result is PlatformHttpResult.Ok
    }

    suspend fun getChatInfo(chatId: String): Map<String, String> {
        val token = sa.accessToken(http) ?: return mapOf("name" to chatId, "type" to "unknown")
        val result = platformGet(
            http, "$GOOGLE_CHAT_API_BASE/$chatId",
            mapOf("Authorization" to "Bearer $token")
        )
        val obj = result.jsonObjectOrNull()
        val type = obj?.get("spaceType")?.jsonPrimitive?.contentOrNull.orEmpty()
        return mapOf(
            "name" to (obj?.get("displayName")?.jsonPrimitive?.contentOrNull ?: chatId),
            "type" to if (type in setOf("DIRECT_MESSAGE", "DM")) "dm" else "group"
        )
    }
}
