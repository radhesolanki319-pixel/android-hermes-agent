package com.hermes.agent.plugins.platforms.teams

import android.util.Log
import com.hermes.agent.plugins.platforms.PlatformConnectionState
import com.hermes.agent.plugins.platforms.PlatformDedup
import com.hermes.agent.plugins.platforms.PlatformHttpResult
import com.hermes.agent.plugins.platforms.PlatformJson
import com.hermes.agent.plugins.platforms.defaultPlatformHttpClient
import com.hermes.agent.plugins.platforms.extraBool
import com.hermes.agent.plugins.platforms.extraString
import com.hermes.agent.plugins.platforms.platformPostJson
import com.hermes.agent.plugins.platforms.splitTextChunks
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

// Teams adapter — asal `plugins/platforms/teams/adapter.py`
// (`TeamsAdapter`, 856 lines) ka Android roop.
//
// Transport: microsoft-teams-apps SDK + aiohttp webhook server.
// Android par koi Teams SDK nahi — Bot Framework REST API seedha
// OkHttp se chalti hai: token `login.microsoftonline.com`, send
// `{service_url}v3/conversations/{id}/activities`, attachments
// `contentUrl` se download. Inbound `POST /api/messages` activity
// JSON — phone par sunne wala socket nahi, `handleWebhookActivity`
// entry point gateway route se judta hai (HermesApp wiring pending).
//
// Android form: webhook entry point + REST send + Adaptive Card
// approval prompts (REST body me). Token/config sirf user-saved jagah se.

/** Max message length — asal `MAX_MESSAGE_LENGTH = 28000`. */
const val TEAMS_MAX_MESSAGE_LENGTH = 28000

/** Default port/host — asal `TEAMS_PORT = 3978`, host None = dual-stack. */
const val TEAMS_DEFAULT_PORT = 3978

/** Default service URL — asal `TEAMS_SERVICE_URL`. */
const val TEAMS_DEFAULT_SERVICE_URL = "https://smba.trafficmanager.net/teams/"

/** Approval command budget — asal `_EA_CMD_BUDGET = 2000`. */
const val TEAMS_APPROVAL_CMD_BUDGET = 2000

/** Bot Framework token endpoint — asal `_bf_token_request`. */
fun teamsTokenUrl(tenantId: String): String =
    "https://login.microsoftonline.com/$tenantId/oauth2/v2.0/token"

/** Service-URL allowlist — asal SSRF guard (exact hosts, https only). */
fun isAllowedTeamsServiceHost(host: String): Boolean = host.lowercase() in setOf(
    "smba.trafficmanager.net",
    "smba.infra.gov.teams.microsoft.us"
)

/** Service URL validate — asal `_validate_teams_service_url`. */
fun validateTeamsServiceUrl(raw: String): String? {
    return try {
        val u = java.net.URL(raw)
        if (u.protocol != "https") return null
        if (!isAllowedTeamsServiceHost(u.host)) return null
        raw.trimEnd('/') + "/"
    } catch (e: Exception) {
        null
    }
}

/** Conversation-id regex — asal allowlist. */
fun isValidTeamsConversationId(id: String): Boolean =
    Regex("^[A-Za-z0-9:@\\-_.]+$").matches(id)

/** Adapter config — asal `extra` + env wale keys (extra jeetta hai). */
data class TeamsAdapterConfig(
    val clientId: String,
    val clientSecret: String,
    val tenantId: String,
    val port: Int = TEAMS_DEFAULT_PORT,
    val host: String? = null,
    val serviceUrl: String = TEAMS_DEFAULT_SERVICE_URL,
    val requireMention: Boolean = false,
    val allowedUsers: Set<String> = emptySet(),
    val allowAllUsers: Boolean = false,
    val homeChannel: String? = null,
    val extra: Map<String, Any?> = emptyMap()
) {
    companion object {
        fun fromExtra(clientId: String, clientSecret: String, tenantId: String, extra: Map<String, Any?>): TeamsAdapterConfig =
            TeamsAdapterConfig(
                clientId = clientId,
                clientSecret = clientSecret,
                tenantId = tenantId,
                port = (extra["port"] as? Number)?.toInt()
                    ?: extra["port"]?.toString()?.toIntOrNull() ?: TEAMS_DEFAULT_PORT,
                host = extraString(extra, "host"),
                serviceUrl = extraString(extra, "service_url") ?: TEAMS_DEFAULT_SERVICE_URL,
                requireMention = extraBool(extra, "require_mention", false),
                allowedUsers = (extra["allowed_users"] as? Collection<*>)
                    ?.mapNotNull { it?.toString() }?.toSet() ?: emptySet(),
                allowAllUsers = extraBool(extra, "allow_all_users", false),
                homeChannel = extraString(extra, "home_channel"),
                extra = extra
            )
    }
}

/** Inbound Teams activity — asal `_on_message` ka `MessageEvent`. */
data class TeamsInboundEvent(
    val text: String,
    val chatId: String,
    val chatType: String,
    val userId: String,
    val userName: String,
    val messageId: String,
    val guildId: String?,
    val mediaUrls: List<String> = emptyList(),
    val mediaTypes: List<String> = emptyList(),
    val raw: JsonObject
)

/** Approval choice — asal `hermes_action` values. */
fun teamsApprovalChoice(action: String): String? = when (action) {
    "approve_once" -> "once"
    "approve_session" -> "session"
    "approve_always" -> "always"
    "deny" -> "deny"
    else -> null
}

/** Approval card body — asal `_send_exec_approval_prompt` (AdaptiveCard v1.4). */
fun teamsApprovalCard(sessionKey: String, cmd: String, desc: String): JsonObject {
    val shortCmd = cmd.take(200)
    fun action(actionName: String, title: String): JsonObject = buildJsonObject {
        put("type", "Action.Execute")
        put("title", title)
        put("verb", "hermes_approve")
        put("data", buildJsonObject {
            put("session_key", sessionKey)
            put("cmd", shortCmd)
            put("desc", desc)
            put("hermes_action", actionName)
        })
    }
    return buildJsonObject {
        put("\$schema", "http://adaptivecards.io/schemas/adaptive-card.json")
        put("type", "AdaptiveCard")
        put("version", "1.4")
        put("body", kotlinx.serialization.json.JsonArray(listOf(
            buildJsonObject {
                put("type", "TextBlock")
                put("text", "Hermes approval: $shortCmd")
                put("wrap", true)
            },
            buildJsonObject {
                put("type", "TextBlock")
                put("text", desc)
                put("wrap", true)
            }
        )))
        put("actions", kotlinx.serialization.json.JsonArray(listOf(
            action("approve_once", "Once"),
            action("approve_session", "Session"),
            action("approve_always", "Always"),
            action("deny", "Deny")
        )))
    }
}

class TeamsAdapter(
    private val config: TeamsAdapterConfig,
    private val onMessage: suspend (TeamsInboundEvent) -> String?,
    private val onCardAction: (suspend (sessionKey: String, choice: String, userId: String) -> Boolean)? = null,
    httpClient: OkHttpClient? = null
) {
    private val http: OkHttpClient = httpClient ?: defaultPlatformHttpClient()
    private val tokenMutex = Mutex()
    private var cachedToken: String? = null
    private var tokenExpiresAtMillis: Long = 0

    @Volatile var state: PlatformConnectionState = PlatformConnectionState.DISCONNECTED
        private set
    @Volatile var fatalError: String? = null
        private set

    private val dedup = PlatformDedup(maxSize = 1000)
    private val sentIds = ArrayDeque<String>()
    private val conversationRefs = HashMap<String, JsonObject>()
    private val serviceUrl: String = validateTeamsServiceUrl(config.serviceUrl)
        ?: TEAMS_DEFAULT_SERVICE_URL

    /** Asal `connect()` — credentials hain toh tayyar; webhook route se judta hai. */
    fun connect(): Boolean {
        if (config.clientId.isBlank() || config.clientSecret.isBlank() || config.tenantId.isBlank()) {
            state = PlatformConnectionState.FATAL
            fatalError = "teams_missing_credentials"
            return false
        }
        state = PlatformConnectionState.CONNECTED
        return true
    }

    fun disconnect() {
        state = PlatformConnectionState.DISCONNECTED
    }

    /** Bot Framework token — asal `_bf_token_request`, 5-min margin cache. */
    suspend fun botFrameworkToken(): String? = tokenMutex.withLock {
        if (cachedToken != null && System.currentTimeMillis() < tokenExpiresAtMillis - 300_000) {
            return@withLock cachedToken
        }
        val form = okhttp3.FormBody.Builder()
            .add("grant_type", "client_credentials")
            .add("client_id", config.clientId)
            .add("client_secret", config.clientSecret)
            .add("scope", "https://api.botframework.com/.default")
            .build()
        val req = okhttp3.Request.Builder().url(teamsTokenUrl(config.tenantId)).post(form).build()
        val result = try {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) null else runCatching {
                    PlatformJson.parseToJsonElement(text) as? JsonObject
                }.getOrNull()
            }
        } catch (e: Exception) {
            Log.w("TeamsAdapter", "BF token fail: ${e.message}")
            null
        } ?: return@withLock null
        val token = result["access_token"]?.jsonPrimitive?.contentOrNull ?: return@withLock null
        val expiresIn = result["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600
        cachedToken = token
        tokenExpiresAtMillis = System.currentTimeMillis() + expiresIn * 1000
        token
    }

    /**
     * Asal `_on_message` — Bot Framework activity JSON.
     * Returns true agar agent ko bheja gaya.
     */
    suspend fun handleWebhookActivity(activity: JsonObject): Boolean {
        val type = activity["type"]?.jsonPrimitive?.contentOrNull
        if (type == "invoke") {
            handleCardAction(activity)
            return false
        }
        if (type != "message") return false
        val activityId = activity["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (activityId.isEmpty() || !dedup.remember(activityId)) return false
        val from = activity["from"]?.jsonObject
        val senderId = from?.get("aadObjectId")?.jsonPrimitive?.contentOrNull
            ?: from?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()
        val recipientId = activity["recipient"]?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()
        // Apna message ignore — asal sender check (bare + `28:<app id>`).
        val botIds = setOf(config.clientId, "28:${config.clientId}")
        if (senderId in botIds || recipientId in botIds) return false
        val conversation = activity["conversation"]?.jsonObject ?: return false
        val conversationId = conversation["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (conversationId.isEmpty()) return false
        conversationRefs[conversationId] = conversation
        val convType = conversation["conversationType"]?.jsonPrimitive?.contentOrNull ?: "personal"
        var text = activity["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        // Mention gate (non-personal only) — asal `_require_mention`.
        if (convType != "personal" && config.requireMention) {
            val entities = activity["entities"]?.jsonArray.orEmpty()
            val mentioned = entities.any { e ->
                val mentioned = e.jsonObject["mentioned"]?.jsonObject
                mentioned?.get("id")?.jsonPrimitive?.contentOrNull in botIds
            }
            val hasAtTag = "<at>" in text
            val isReplyToOwn = activity["replyToId"]?.jsonPrimitive?.contentOrNull in sentIds
            if (!mentioned && !hasAtTag && !isReplyToOwn) return false
            text = text.replace(Regex("<at>.*?</at>"), "").trim()
        }
        val chatType = when (convType) {
            "personal" -> "dm"
            "groupChat" -> "group"
            "channel" -> "channel"
            else -> "dm"
        }
        val event = TeamsInboundEvent(
            text = text,
            chatId = conversationId,
            chatType = chatType,
            userId = senderId,
            userName = from?.get("name")?.jsonPrimitive?.contentOrNull ?: senderId,
            messageId = activityId,
            guildId = conversation["tenantId"]?.jsonPrimitive?.contentOrNull ?: config.tenantId,
            raw = activity
        )
        val reply = onMessage(event)
        if (!reply.isNullOrEmpty()) send(conversationId, reply)
        return true
    }

    /** Asal `_on_card_action` — approval card click, default-deny gate. */
    private suspend fun handleCardAction(activity: JsonObject) {
        val value = activity["value"]?.jsonObject ?: return
        if (value["verb"]?.jsonPrimitive?.contentOrNull != "hermes_approve") return
        val data = value["data"]?.jsonObject ?: return
        val sessionKey = data["session_key"]?.jsonPrimitive?.contentOrNull ?: return
        val choice = teamsApprovalChoice(data["hermes_action"]?.jsonPrimitive?.contentOrNull.orEmpty()) ?: return
        val clicker = activity["from"]?.jsonObject
        val clickerId = clicker?.get("aadObjectId")?.jsonPrimitive?.contentOrNull
            ?: clicker?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty()
        // Default-deny: allow-all ya allowlist me hona chahiye.
        val allowed = config.allowAllUsers ||
            "*" in config.allowedUsers || clickerId in config.allowedUsers
        if (!allowed) {
            Log.w("TeamsAdapter", "card action denied for $clickerId")
            return
        }
        onCardAction?.invoke(sessionKey, choice, clickerId)
    }

    /** Asal `send()` — reply (digits reply_to) else send; group 400 par fallback. */
    suspend fun send(chatId: String, content: String, replyTo: String? = null): Boolean {
        if (!isValidTeamsConversationId(chatId)) return false
        val token = botFrameworkToken() ?: return false
        var ok = true
        for (chunk in splitTextChunks(content, TEAMS_MAX_MESSAGE_LENGTH)) {
            val sent = sendActivity(token, chatId, chunk, replyTo)
                || sendActivity(token, chatId, chunk, null)
            if (!sent) ok = false
        }
        return ok
    }

    private suspend fun sendActivity(token: String, chatId: String, text: String, replyTo: String?): Boolean {
        val url = "${serviceUrl}v3/conversations/$chatId/activities"
        val payload = buildJsonObject {
            put("type", "message")
            put("text", text)
            put("textFormat", "markdown")
            if (replyTo != null && replyTo.all { it.isDigit() } && replyTo != "0") {
                put("replyToId", replyTo)
            }
        }
        val result = platformPostJson(
            http, url,
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            mapOf("Authorization" to "Bearer $token")
        )
        if (result is PlatformHttpResult.Ok) {
            result.jsonObjectOrNull()?.get("id")?.jsonPrimitive?.contentOrNull?.let { id ->
                sentIds.addLast(id)
                while (sentIds.size > 500) sentIds.removeFirst()
            }
            return true
        }
        return false
    }

    /** Asal `_send_exec_approval_prompt` — Adaptive Card bhejta hai. */
    suspend fun sendApprovalPrompt(chatId: String, sessionKey: String, cmd: String, desc: String): Boolean {
        val token = botFrameworkToken() ?: return false
        val url = "${serviceUrl}v3/conversations/$chatId/activities"
        val payload = buildJsonObject {
            put("type", "message")
            put("attachments", kotlinx.serialization.json.JsonArray(listOf(
                buildJsonObject {
                    put("contentType", "application/vnd.microsoft.card.adaptive")
                    put("content", teamsApprovalCard(sessionKey, cmd.take(TEAMS_APPROVAL_CMD_BUDGET), desc))
                }
            )))
        }
        val result = platformPostJson(
            http, url,
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            mapOf("Authorization" to "Bearer $token")
        )
        return result is PlatformHttpResult.Ok
    }

    /** Asal `send_typing` — typing activity, galti daba di jati hai. */
    suspend fun sendTyping(chatId: String) {
        val token = botFrameworkToken() ?: return
        val url = "${serviceUrl}v3/conversations/$chatId/activities"
        val payload = buildJsonObject { put("type", "typing") }
        platformPostJson(
            http, url,
            PlatformJson.encodeToString(JsonObject.serializer(), payload),
            mapOf("Authorization" to "Bearer $token")
        )
    }

    fun getChatInfo(chatId: String): Map<String, String> =
        mapOf("name" to chatId, "type" to "unknown", "chat_id" to chatId)
}
