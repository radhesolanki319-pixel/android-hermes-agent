package com.hermes.agent.tools

import com.hermes.agent.providers.ProviderKeyStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Discord tools — PARITY_LIST §6a (`discord` + `discord_admin` toolsets).
 *
 * Asal roop: `tools/discord_tool.py` (634 lines) — Discord server
 * introspection + management (REST API + bot token). 15 actions, do tools
 * ek hi action table baant-te hain: `discord` (core — fetch_messages,
 * search_members, create_thread) aur `discord_admin` (baaki 12).
 *
 * Android roop ke niyam (pakka):
 * - **SDK nahi, seedha REST** — asal `urllib` ki jagah OkHttp
 *   ([OkHttpDiscordHttp]); URI, query kram, body aakaar aur galti
 *   sandesh asal jaise hi hain. Body limits bhi wahi (response 4 MB,
 *   error body 64 KB).
 * - **Token sirf Settings se** — `DISCORD_BOT_TOKEN` `ProviderKeyStore`
 *   ke slot `discord_bot_token` me rehta hai; koi baked/default token
 *   nahi. Bina token ke tool dikhta hi nahi (`isAvailable()`).
 * - **Capability detection** — `GET /applications/@me` ke flags se
 *   privileged intents (GUILD_MEMBERS / MESSAGE_CONTENT) pehchane jate
 *   hain; schema usi hisaab se filter hota hai. Detection fail ho toh
 *   permissive default (sab actions dikhte hain, call-time 403 guidance
 *   deta hai). Disk cache 24h TTL, token key = sha256[:16].
 * - **Schema prompt-cache ke liye stable hai** — cold start par
 *   permissive default pin hota hai; background detection sirf agle
 *   process ke liye disk cache bharta hai (asal jaisa).
 * - **Allowlist** — `discord.server_actions` (comma string ya list);
 *   handler bhi dobara jaanchta hai (stale schema se denied action na
 *   nikle). Config padhna injectable hai ([DiscordActionRunner] ka
 *   `loadAllowedActions`).
 * - **Galti ka envelope app-standard hai** — `ToolJson.error`
 *   (`{"success": false, "error": ...}`); sandesh ka text asal jaisa
 *   hai. `Unknown action` par Python ka `available_actions` extra bhi
 *   isi envelope me joda jata hai.
 * - **Chhote farq (oracle se pakke):** `list_pins` ki key `"pinned_messages"` hai
 *   aur rows chhote hain (id/content[:200]/author-username/timestamp); channel ka
 *   naam na ho toh `""`; role color 0 par `null`; channel_info ki position bina
 *   default ke `null`; bina token ke sandesh chhota `"DISCORD_BOT_TOKEN not configured."`.
 *   Malformed Discord jawab (jaise bina `id` ke message) par Python KeyError se
 *   "Unexpected error" deta hai, Kotlin `null` lautata hai — sirf toote jawab par farq.
 * - **Toolsets wiring baad me** — `Toolsets.kt` loop ke paas hai
 *   (in-flight), isliye `toolsets` abhi literal `"discord"` /
 *   `"discord_admin"` strings hain; wiring step me `Toolsets.DISCORD` /
 *   `Toolsets.DISCORD_ADMIN` constants par aana hai.
 */

const val DISCORD_API_BASE: String = "https://discord.com/api/v10"
const val DISCORD_BOT_TOKEN_SLOT: String = "discord_bot_token"
const val DISCORD_RESPONSE_BODY_MAX_BYTES: Int = 4 * 1024 * 1024
const val DISCORD_ERROR_BODY_MAX_BYTES: Int = 64 * 1024
const val DISCORD_CAPABILITY_DISK_TTL_SECONDS: Long = 24 * 3600

/** Application flag bits (GET /applications/@me → "flags"). */
const val DISCORD_FLAGS_GUILD_MEMBERS: Int = (1 shl 14) or (1 shl 15)
const val DISCORD_FLAGS_MESSAGE_CONTENT: Int = (1 shl 18) or (1 shl 19)

/** Discord API galti — status + body (asal `DiscordAPIError`). */
class DiscordApiError(val status: Int, val body: String) :
    RuntimeException("Discord API error $status: $body")

/** Raw HTTP jawab — status + body bytes (null = koi body nahi). */
data class DiscordHttpResponse(val status: Int, val body: ByteArray?)

/**
 * HTTP ka chhota darwaza — asal call OkHttp se; jaanch me fake.
 * Transport fail par exception phenkta hai.
 */
fun interface DiscordHttp {
    fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?): DiscordHttpResponse
}

/** OkHttp par based [DiscordHttp] (production). */
class OkHttpDiscordHttp(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) : DiscordHttp {
    override fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?
    ): DiscordHttpResponse {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val requestBody = body?.toRequestBody("application/json".toMediaType())
        builder.method(method, requestBody)
        client.newCall(builder.build()).execute().use { response ->
            val bytes = response.body?.bytes()
            return DiscordHttpResponse(response.code, bytes)
        }
    }
}

/** Capability detection ka natija (asal caps dict). */
data class DiscordCapabilities(
    val hasMembersIntent: Boolean = true,
    val hasMessageContent: Boolean = true,
    val detected: Boolean = false
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("has_members_intent", hasMembersIntent)
        put("has_message_content", hasMessageContent)
        put("detected", detected)
    }

    companion object {
        val PERMISSIVE = DiscordCapabilities(true, true, false)

        fun fromJson(obj: JsonObject): DiscordCapabilities? {
            // has_members_intent hona hi chahiye (asal `_load_caps_from_disk` ki shart);
            // has_message_content na ho toh Python `.get` default True lagata hai.
            val members = obj["has_members_intent"]?.jsonPrimitive?.contentOrNull
                ?.toBooleanStrictOrNull() ?: return null
            val content = obj["has_message_content"]?.jsonPrimitive?.contentOrNull
                ?.toBooleanStrictOrNull() ?: true
            val detected = obj["detected"]?.jsonPrimitive?.contentOrNull
                ?.toBooleanStrictOrNull() ?: false
            return DiscordCapabilities(members, content, detected)
        }
    }
}

private val discordJson = Json { ignoreUnknownKeys = true }

/** UTF-8 sakhti se decode karo (galat bytes par exception — asal `bytes.decode("utf-8")` jaisa). */
fun decodeUtf8Strict(bytes: ByteArray): String {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
}

fun sha256Hex16(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(16)
}

/** Discord REST client — request building, limits, capability detection. */
class DiscordClient(
    private val tokenProvider: () -> String?,
    private val http: DiscordHttp,
    /** Disk cache ka ghar (`cache/discord_capabilities.json`); null = sirf memory. */
    private val hermesHome: File? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    /** Background detection on/off (jaanch me band rakho). */
    private val backgroundDetection: Boolean = true
) {
    private val capabilityCache = mutableMapOf<String, DiscordCapabilities>()
    private val bgStarted = mutableSetOf<String>()

    fun botToken(): String? = (tokenProvider()?.trim() ?: "").ifEmpty { null }

    fun capabilityDiskCachePath(): File? =
        hermesHome?.let { File(it, "cache/discord_capabilities.json") }

    private fun tokenCacheKey(token: String): String = sha256Hex16(token)

    private fun readCapsFile(path: File): Map<String, JsonElement> {
        return try {
            val text = path.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val parsed = discordJson.parseToJsonElement(text)
            if (parsed is JsonObject) parsed.toMap() else emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun loadCapsFromDisk(token: String): DiscordCapabilities? {
        return try {
            val path = capabilityDiskCachePath() ?: return null
            val entry = readCapsFile(path)[tokenCacheKey(token)] as? JsonObject ?: return null
            val ts = entry["ts"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 0.0
            if (nowMillis() / 1000.0 - ts > DISCORD_CAPABILITY_DISK_TTL_SECONDS) return null
            val caps = entry["caps"] as? JsonObject ?: return null
            DiscordCapabilities.fromJson(caps)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCapsToDisk(token: String, caps: DiscordCapabilities) {
        try {
            val path = capabilityDiskCachePath() ?: return
            path.parentFile?.mkdirs()
            val data = readCapsFile(path).toMutableMap()
            data[tokenCacheKey(token)] = buildJsonObject {
                put("caps", caps.toJson())
                put("ts", nowMillis() / 1000.0)
            }
            val tmp = File(path.parentFile, path.name + ".tmp")
            tmp.writeText(
                Json.encodeToString(JsonObject.serializer(), JsonObject(data)),
                Charsets.UTF_8
            )
            tmp.renameTo(path)
        } catch (_: Exception) {
            // Disk-cache write fail — debug hi (asal bhi chup-chaap chhodta hai).
        }
    }

    private fun readLimitedBody(bytes: ByteArray?, limit: Int, label: String): ByteArray {
        val data = bytes ?: ByteArray(0)
        if (data.size > limit) {
            throw DiscordApiError(502, "Discord API $label exceeded $limit bytes.")
        }
        return data
    }

    /**
     * Asal `_discord_request` — URL + headers + body banao, jawab parse karo.
     * 204 → null; HTTP galti → [DiscordApiError] (status + error body).
     */
    fun discordRequest(
        method: String,
        path: String,
        token: String,
        params: List<Pair<String, String>>? = null,
        body: JsonObject? = null
    ): JsonElement? {
        var url = DISCORD_API_BASE + path
        if (!params.isNullOrEmpty()) {
            url += "?" + params.joinToString("&") { (k, v) ->
                URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
            }
        }
        val bodyBytes = body?.let {
            Json.encodeToString(JsonObject.serializer(), it).toByteArray(Charsets.UTF_8)
        }
        val headers = mapOf(
            "Authorization" to "Bot $token",
            "Content-Type" to "application/json",
            "User-Agent" to "Hermes-Agent (https://github.com/NousResearch/hermes-agent)"
        )
        val response = http.request(method, url, headers, bodyBytes)
        if (response.status == 204) return null
        if (response.status in 200..299) {
            val data = readLimitedBody(response.body, DISCORD_RESPONSE_BODY_MAX_BYTES, "response body")
            return discordJson.parseToJsonElement(decodeUtf8Strict(data))
        }
        val errorBody = try {
            // Asal Python error body ko errors="replace" se decode karta hai
            // (toote bytes par U+FFFD) — strict decode nahi.
            String(readLimitedBody(response.body, DISCORD_ERROR_BODY_MAX_BYTES, "error body"), Charsets.UTF_8)
        } catch (tooLarge: DiscordApiError) {
            tooLarge.body
        } catch (_: Exception) {
            ""
        }
        throw DiscordApiError(response.status, errorBody)
    }

    /** Asal `_fetch_capabilities` — GET /applications/@me; fail par permissive. */
    fun fetchCapabilities(token: String): DiscordCapabilities {
        var caps = DiscordCapabilities.PERMISSIVE
        try {
            val app = discordRequest("GET", "/applications/@me", token) as? JsonObject
            val flags = app?.get("flags")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            caps = DiscordCapabilities(
                hasMembersIntent = (flags and DISCORD_FLAGS_GUILD_MEMBERS) != 0,
                hasMessageContent = (flags and DISCORD_FLAGS_MESSAGE_CONTENT) != 0,
                detected = true
            )
        } catch (_: Exception) {
            // Detection best-effort hai — fail par permissive (asal jaisa).
        }
        return caps
    }

    /** Asal `_detect_capabilities` — blocking, per-token cached; `force` dobara fetch karta hai. */
    fun detectCapabilities(token: String, force: Boolean = false): DiscordCapabilities {
        if (!force) capabilityCache[token]?.let { return it }
        val caps = fetchCapabilities(token)
        capabilityCache[token] = caps
        return caps
    }

    /**
     * Asal `_detect_capabilities_nonblocking` — memory → fresh disk → permissive
     * default + background detection (agle process ke liye disk cache bharta hai).
     */
    fun detectCapabilitiesNonblocking(token: String): DiscordCapabilities {
        capabilityCache[token]?.let { return it }
        loadCapsFromDisk(token)?.let {
            capabilityCache[token] = it
            return it
        }
        val capsDefault = DiscordCapabilities.PERMISSIVE
        capabilityCache[token] = capsDefault
        if (backgroundDetection && bgStarted.add(token)) {
            val t = Thread({
                try {
                    val caps = fetchCapabilities(token)
                    if (caps.detected) saveCapsToDisk(token, caps)
                } catch (_: Exception) {
                }
            }, "discord-caps-detect")
            t.isDaemon = true
            t.start()
        }
        return capsDefault
    }

    /** Background detection ko turant chalao (jaanch ke liye; asal thread ka kaam). */
    fun fetchAndSaveCapabilities(token: String) {
        val caps = fetchCapabilities(token)
        if (caps.detected) saveCapsToDisk(token, caps)
    }

    /** Test hook — detection cache saaf karo (asal `_reset_capability_cache`). */
    fun resetCapabilityCache() {
        capabilityCache.clear()
        bgStarted.clear()
    }

    /** Tool available hai? — sirf tab jab bot token configured ho. */
    fun checkRequirements(): Boolean = botToken() != null
}

// -- summaries (asal `_member_summary` / `_message_summary`) --

fun channelTypeName(typeId: Int): String = when (typeId) {
    0 -> "text"
    2 -> "voice"
    4 -> "category"
    5 -> "announcement"
    10 -> "announcement_thread"
    11 -> "public_thread"
    12 -> "private_thread"
    13 -> "stage"
    15 -> "forum"
    16 -> "media"
    else -> "unknown($typeId)"
}

/** Member row; `full` par avatar/join fields bhi (key order asal jaisa). */
fun memberSummary(m: JsonObject, full: Boolean): JsonObject {
    val user = m["user"] as? JsonObject ?: JsonObject(emptyMap())
    val row = buildJsonObject {
        put("user_id", user["id"]?.jsonPrimitive?.contentOrNull)
        put("username", user["username"]?.jsonPrimitive?.contentOrNull)
        put("display_name", user["global_name"]?.jsonPrimitive?.contentOrNull)
        put("nickname", m["nick"]?.jsonPrimitive?.contentOrNull)
        put("avatar", user["avatar"]?.jsonPrimitive?.contentOrNull)
        put("bot", user["bot"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
        put("roles", m["roles"] as? JsonArray ?: JsonArray(emptyList()))
        put("joined_at", m["joined_at"]?.jsonPrimitive?.contentOrNull)
        put("premium_since", m["premium_since"]?.jsonPrimitive?.contentOrNull)
    }
    return if (full) row else JsonObject(
        row.filterKeys { it !in setOf("avatar", "joined_at", "premium_since") }
    )
}

fun messageSummary(msg: JsonObject): JsonObject {
    val author = msg["author"] as? JsonObject ?: JsonObject(emptyMap())
    return buildJsonObject {
        put("id", msg["id"]?.jsonPrimitive?.contentOrNull)
        put("content", msg["content"]?.jsonPrimitive?.contentOrNull ?: "")
        put("author", buildJsonObject {
            put("id", author["id"]?.jsonPrimitive?.contentOrNull)
            put("username", author["username"]?.jsonPrimitive?.contentOrNull)
            put("display_name", author["global_name"]?.jsonPrimitive?.contentOrNull)
            put("bot", author["bot"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
        })
        put("timestamp", msg["timestamp"]?.jsonPrimitive?.contentOrNull)
        put("edited_timestamp", msg["edited_timestamp"]?.jsonPrimitive?.contentOrNull)
        put("attachments", JsonArray(
            (msg["attachments"] as? JsonArray ?: JsonArray(emptyList())).map { a ->
                val ao = a as? JsonObject ?: JsonObject(emptyMap())
                buildJsonObject {
                    put("filename", ao["filename"]?.jsonPrimitive?.contentOrNull)
                    put("url", ao["url"]?.jsonPrimitive?.contentOrNull)
                    put("size", ao["size"]?.jsonPrimitive?.intOrNull)
                }
            }
        ))
        val reactions = msg["reactions"] as? JsonArray
        put("reactions", if (reactions == null) JsonArray(emptyList()) else JsonArray(
            reactions.map { r ->
                val ro = r as? JsonObject ?: JsonObject(emptyMap())
                val emoji = ro["emoji"] as? JsonObject ?: JsonObject(emptyMap())
                buildJsonObject {
                    put("emoji", emoji["name"]?.jsonPrimitive?.contentOrNull)
                    put("count", ro["count"]?.jsonPrimitive?.intOrNull ?: 0)
                }
            }
        ))
        put("pinned", msg["pinned"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
    }
}

/** Discord list endpoints par 100 ki cap (asal `_limit_param`). */
fun discordLimitParam(limit: Any?, default: Int): String {
    val n = when (limit) {
        is Number -> limit.toInt()
        is String -> limit.toIntOrNull() ?: return minOf(default, 100).toString()
        else -> return minOf(default, 100).toString()
    }
    return minOf(n, 100).toString()
}

// -- action manifest (asal `_ACTION_MANIFEST` — order schema/enum order hai) --

data class DiscordActionDef(val name: String, val sig: String, val description: String)

val DISCORD_ACTION_MANIFEST: List<DiscordActionDef> = listOf(
    DiscordActionDef("list_guilds", "()", "list servers the bot is in"),
    DiscordActionDef("server_info", "(guild_id)", "server details + member counts"),
    DiscordActionDef("list_channels", "(guild_id)", "all channels grouped by category"),
    DiscordActionDef("channel_info", "(channel_id)", "single channel details"),
    DiscordActionDef("list_roles", "(guild_id)", "roles sorted by position"),
    DiscordActionDef("member_info", "(guild_id, user_id)", "lookup a specific member"),
    DiscordActionDef("search_members", "(guild_id, query)", "find members by name prefix"),
    DiscordActionDef("fetch_messages", "(channel_id)", "recent messages; optional before/after snowflakes"),
    DiscordActionDef("list_pins", "(channel_id)", "pinned messages in a channel"),
    DiscordActionDef("pin_message", "(channel_id, message_id)", "pin a message"),
    DiscordActionDef("unpin_message", "(channel_id, message_id)", "unpin a message"),
    DiscordActionDef("delete_message", "(channel_id, message_id)", "delete a message"),
    DiscordActionDef("create_thread", "(channel_id, name)", "create a public thread; optional message_id anchor"),
    DiscordActionDef("add_role", "(guild_id, user_id, role_id)", "assign a role"),
    DiscordActionDef("remove_role", "(guild_id, user_id, role_id)", "remove a role")
)

val DISCORD_REQUIRED_PARAMS: Map<String, List<String>> =
    DISCORD_ACTION_MANIFEST.associate { def ->
        def.name to def.sig.trim('(', ')').split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

/** Core trio (asal `_CORE_ACTION_NAMES`). */
val DISCORD_CORE_ACTIONS: Set<String> = setOf("fetch_messages", "search_members", "create_thread")

/** GUILD_MEMBERS intent wale actions (asal `_INTENT_GATED_MEMBERS`). */
val DISCORD_INTENT_GATED_MEMBERS: Set<String> = setOf("member_info", "search_members")

val DISCORD_TOOL_DESCRIPTIONS: Map<String, Pair<String, String>> = mapOf(
    "discord_admin" to (
        "Manage a Discord server via the REST API." to
            "Call list_guilds first to discover guild_ids, then list_channels for " +
                "channel_ids. Runtime errors will tell you if the bot lacks a specific " +
                "per-guild permission (e.g. MANAGE_ROLES for add_role)."
        ),
    "discord" to (
        "Read and participate in a Discord server." to
            "Use the channel_id from the current conversation context. " +
                "Use search_members to look up user IDs by name prefix."
        )
)

const val DISCORD_CONTENT_NOTE: String =
    "\n\nNOTE: Bot does NOT have the MESSAGE_CONTENT privileged intent. " +
        "{names} will return message metadata (author, " +
        "timestamps, attachments, reactions, pin state) but `content` will be " +
        "empty for messages not sent as a direct mention to the bot or in DMs. " +
        "Enable the intent in the Discord Developer Portal to see all content."

/** `discord.server_actions` allowlist parse karo (asal `_load_allowed_actions_config` ka core). */
fun parseDiscordServerActions(raw: Any?): List<String>? {
    if (raw == null || raw == "") return null
    val names: List<String> = when (raw) {
        is String -> raw.split(",")
        is List<*> -> raw.map { it.toString() }
        else -> return null
    }
    val cleaned = names.map { it.trim() }.filter { it.isNotEmpty() }
    val known = DISCORD_ACTION_MANIFEST.map { it.name }.toSet()
    return cleaned.filter { it in known }
}

/** Intents + allowlist se dikhne wale actions (asal `_available_actions`). */
fun availableDiscordActions(caps: DiscordCapabilities, allowlist: List<String>?): List<String> {
    val membersOk = caps.hasMembersIntent
    return DISCORD_ACTION_MANIFEST.map { it.name }.filter { name ->
        (membersOk || name !in DISCORD_INTENT_GATED_MEMBERS) &&
            (allowlist == null || name in allowlist)
    }
}

/** Tool schema banao (asal `_build_schema`); khaali list par null. */
fun buildDiscordSchema(
    actions: List<String>,
    caps: DiscordCapabilities? = null,
    toolName: String = "discord"
): JsonObject? {
    if (actions.isEmpty()) return null
    val capsValue = caps ?: DiscordCapabilities()
    val manifestBlock = DISCORD_ACTION_MANIFEST
        .filter { it.name in actions }
        .joinToString("\n") { "  ${it.name}${it.sig}  — ${it.description}" }
    var contentNote = ""
    val affected = setOf("fetch_messages", "list_pins") intersect actions.toSet()
    if (affected.isNotEmpty() && capsValue.detected && !capsValue.hasMessageContent) {
        contentNote = DISCORD_CONTENT_NOTE.replace(
            "{names}", affected.sorted().joinToString(" and ")
        )
    }
    val (lead, guidance) = DISCORD_TOOL_DESCRIPTIONS[toolName]
        ?: DISCORD_TOOL_DESCRIPTIONS["discord"]!!
    val description = "$lead\n\nAvailable actions:\n$manifestBlock\n\n$guidance$contentNote"
    return buildJsonObject {
        put("name", toolName)
        put("description", description)
        put("parameters", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(actions.map { JsonPrimitive(it) }))
                })
                put("guild_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Discord server (guild) ID.")
                })
                put("channel_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Discord channel ID.")
                })
                put("user_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Discord user ID.")
                })
                put("role_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Discord role ID.")
                })
                put("message_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Discord message ID.")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Member name prefix to search for (search_members).")
                })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "New thread name (create_thread).")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", 100)
                    put("description", "Max results (default 50). Applies to fetch_messages, search_members.")
                })
                put("before", buildJsonObject {
                    put("type", "string")
                    put("description", "Snowflake ID for reverse pagination (fetch_messages).")
                })
                put("after", buildJsonObject {
                    put("type", "string")
                    put("description", "Snowflake ID for forward pagination (fetch_messages).")
                })
                put("auto_archive_duration", buildJsonObject {
                    put("type", "integer")
                    put("enum", JsonArray(listOf(60, 1440, 4320, 10080).map { JsonPrimitive(it) }))
                    put("description", "Thread archive duration in minutes (create_thread, default 1440).")
                })
            })
            put("required", JsonArray(listOf(JsonPrimitive("action"))))
        })
    }
}

// -- 403 enrichment (asal `_ACTION_403_HINT` / `_enrich_403`) --

private const val DISCORD_NO_MANAGE_MESSAGES: String = "Bot lacks MANAGE_MESSAGES permission in this channel"
private const val DISCORD_VIEW_HISTORY: String =
    "Bot cannot view this channel (missing VIEW_CHANNEL or READ_MESSAGE_HISTORY)."
private const val DISCORD_ROLE_HIERARCHY: String =
    "Either the bot lacks MANAGE_ROLES, or the target role sits higher than the bot's highest role."

val DISCORD_ACTION_403_HINT: Map<String, String> = mapOf(
    "pin_message" to (
        "$DISCORD_NO_MANAGE_MESSAGES. " +
            "Ask the server admin to grant the bot a role that has MANAGE_MESSAGES, or a per-channel overwrite."
        ),
    "unpin_message" to "$DISCORD_NO_MANAGE_MESSAGES.",
    "delete_message" to "$DISCORD_NO_MANAGE_MESSAGES, or cannot view the channel/message.",
    "create_thread" to "Bot lacks CREATE_PUBLIC_THREADS in this channel, or cannot view it.",
    "add_role" to (
        "$DISCORD_ROLE_HIERARCHY Roles can only be assigned below the bot's own position in the role hierarchy."
        ),
    "remove_role" to DISCORD_ROLE_HIERARCHY,
    "fetch_messages" to DISCORD_VIEW_HISTORY,
    "list_pins" to DISCORD_VIEW_HISTORY,
    "channel_info" to "Bot cannot view this channel (missing VIEW_CHANNEL).",
    "search_members" to (
        "Likely missing the Server Members privileged intent — enable it in the Discord Developer Portal " +
            "under your bot's settings."
        ),
    "member_info" to "Bot cannot see this guild member (missing Server Members intent or insufficient permissions)."
)

fun enrichDiscord403(action: String, body: String): String {
    val hint = DISCORD_ACTION_403_HINT[action]
    val base = "Discord API 403 (forbidden) on '$action'."
    return if (hint != null) "$base $hint (Raw: $body)" else "$base (Raw: $body)"
}

// -- 15 actions (asal `discord_tool.py` ke handlers, wahi kram) --

/** Action params — string fields + optional ints (defaults handler me). */
data class DiscordParams(
    val guildId: String = "",
    val channelId: String = "",
    val userId: String = "",
    val roleId: String = "",
    val messageId: String = "",
    val query: String = "",
    val name: String = "",
    val limit: Any? = null,
    val before: String = "",
    val after: String = "",
    val autoArchiveDuration: Any? = null
)

/** 15 actions — `client.discordRequest` ke upar (asal `_call_*` handlers). */
class DiscordActions(private val client: DiscordClient) {

    private fun listing(key: String, items: List<JsonElement>): JsonObject = buildJsonObject {
        put(key, JsonArray(items))
        put("count", items.size)
    }

    fun listGuilds(token: String): JsonObject {
        val data = client.discordRequest("GET", "/users/@me/guilds", token) as? JsonArray
            ?: return listing("guilds", emptyList())
        return listing("guilds", data.map { g ->
            val go = g as? JsonObject ?: JsonObject(emptyMap())
            buildJsonObject {
                put("id", go["id"]?.jsonPrimitive?.contentOrNull)
                put("name", go["name"]?.jsonPrimitive?.contentOrNull)
                put("icon", go["icon"]?.jsonPrimitive?.contentOrNull)
                put("owner", go["owner"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
                put("permissions", go["permissions"]?.jsonPrimitive?.contentOrNull)
            }
        })
    }

    fun serverInfo(token: String, guildId: String): JsonObject {
        val g = client.discordRequest(
            "GET", "/guilds/$guildId", token, params = listOf("with_counts" to "true")
        ) as? JsonObject ?: JsonObject(emptyMap())
        return buildJsonObject {
            put("id", g["id"]?.jsonPrimitive?.contentOrNull)
            put("name", g["name"]?.jsonPrimitive?.contentOrNull)
            put("description", g["description"]?.jsonPrimitive?.contentOrNull)
            put("icon", g["icon"]?.jsonPrimitive?.contentOrNull)
            put("owner_id", g["owner_id"]?.jsonPrimitive?.contentOrNull)
            put("member_count", g["approximate_member_count"]?.jsonPrimitive?.intOrNull)
            put("online_count", g["approximate_presence_count"]?.jsonPrimitive?.intOrNull)
            put("features", g["features"] as? JsonArray ?: JsonArray(emptyList()))
            put("premium_tier", g["premium_tier"]?.jsonPrimitive?.intOrNull)
            put("premium_subscription_count", g["premium_subscription_count"]?.jsonPrimitive?.intOrNull)
            put("verification_level", g["verification_level"]?.jsonPrimitive?.intOrNull)
        }
    }

    fun listChannels(token: String, guildId: String): JsonObject {
        val data = client.discordRequest("GET", "/guilds/$guildId/channels", token) as? JsonArray
            ?: return buildJsonObject {
                put("channel_groups", JsonArray(emptyList()))
                put("total_channels", 0)
            }
        val channels = data.mapNotNull { it as? JsonObject }
        // Categories pehle position kram me; groups: None (bina category) + har category.
        val cats = channels.filter { it["type"]?.jsonPrimitive?.intOrNull == 4 }
            .sortedBy { it["position"]?.jsonPrimitive?.intOrNull ?: 0 }
        val groups = LinkedHashMap<String?, MutableList<JsonObject>>()
        groups[null] = mutableListOf()
        cats.forEach { c -> groups[c["id"]?.jsonPrimitive?.contentOrNull] = mutableListOf() }
        channels.forEach { ch ->
            if (ch["type"]?.jsonPrimitive?.intOrNull == 4) return@forEach // category khud row nahi
            val parent = ch["parent_id"]?.jsonPrimitive?.contentOrNull
            val key = if (parent in groups) parent else null
            groups.getOrPut(key) { mutableListOf() }.add(buildJsonObject {
                put("id", ch["id"]?.jsonPrimitive?.contentOrNull)
                put("name", ch["name"]?.jsonPrimitive?.contentOrNull ?: "")
                put("type", channelTypeName(ch["type"]?.jsonPrimitive?.intOrNull ?: 0))
                put("position", ch["position"]?.jsonPrimitive?.intOrNull ?: 0)
                put("topic", ch["topic"]?.jsonPrimitive?.contentOrNull)
                put("nsfw", ch["nsfw"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
            })
        }
        groups.values.forEach { rows ->
            rows.sortBy { it["position"]?.jsonPrimitive?.intOrNull ?: 0 }
        }
        val result = mutableListOf<JsonObject>()
        val uncategorized = groups[null].orEmpty()
        if (uncategorized.isNotEmpty()) {
            result.add(buildJsonObject {
                put("category", JsonNull)
                put("channels", JsonArray(uncategorized))
            })
        }
        cats.forEach { c ->
            val catId = c["id"]?.jsonPrimitive?.contentOrNull
            result.add(buildJsonObject {
                put("category", buildJsonObject {
                    put("id", catId)
                    put("name", c["name"]?.jsonPrimitive?.contentOrNull)
                })
                put("channels", JsonArray(groups[catId].orEmpty()))
            })
        }
        val total = result.sumOf { (it["channels"] as? JsonArray)?.size ?: 0 }
        return buildJsonObject {
            put("channel_groups", JsonArray(result))
            put("total_channels", total)
        }
    }

    fun channelInfo(token: String, channelId: String): JsonObject {
        val ch = client.discordRequest("GET", "/channels/$channelId", token) as? JsonObject
            ?: JsonObject(emptyMap())
        return buildJsonObject {
            put("id", ch["id"]?.jsonPrimitive?.contentOrNull)
            put("name", ch["name"]?.jsonPrimitive?.contentOrNull)
            put("type", channelTypeName(ch["type"]?.jsonPrimitive?.intOrNull ?: 0))
            put("guild_id", ch["guild_id"]?.jsonPrimitive?.contentOrNull)
            put("topic", ch["topic"]?.jsonPrimitive?.contentOrNull)
            put("nsfw", ch["nsfw"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
            put("position", ch["position"]?.jsonPrimitive?.intOrNull)
            put("parent_id", ch["parent_id"]?.jsonPrimitive?.contentOrNull)
            put("rate_limit_per_user", ch["rate_limit_per_user"]?.jsonPrimitive?.intOrNull ?: 0)
            put("last_message_id", ch["last_message_id"]?.jsonPrimitive?.contentOrNull)
        }
    }

    fun listRoles(token: String, guildId: String): JsonObject {
        val data = client.discordRequest("GET", "/guilds/$guildId/roles", token) as? JsonArray
            ?: return listing("roles", emptyList())
        val roles = data.mapNotNull { it as? JsonObject }
            .sortedByDescending { it["position"]?.jsonPrimitive?.intOrNull ?: 0 }
        return listing("roles", roles.map { r ->
            val color = r["color"]?.jsonPrimitive?.intOrNull
            buildJsonObject {
                put("id", r["id"]?.jsonPrimitive?.contentOrNull)
                put("name", r["name"]?.jsonPrimitive?.contentOrNull)
                put("color", if (color == null || color == 0) JsonNull else JsonPrimitive("#%06x".format(color)))
                put("position", r["position"]?.jsonPrimitive?.intOrNull ?: 0)
                put("mentionable", r["mentionable"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
                put("managed", r["managed"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
                put("member_count", r["member_count"]?.jsonPrimitive?.intOrNull)
                put("hoist", r["hoist"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false)
            }
        })
    }

    fun memberInfo(token: String, guildId: String, userId: String): JsonObject {
        val m = client.discordRequest("GET", "/guilds/$guildId/members/$userId", token) as? JsonObject
            ?: JsonObject(emptyMap())
        return memberSummary(m, full = true)
    }

    fun searchMembers(token: String, guildId: String, query: String, limit: Any?): JsonObject {
        val data = client.discordRequest(
            "GET", "/guilds/$guildId/members/search", token,
            params = listOf("query" to query, "limit" to discordLimitParam(limit, 20))
        ) as? JsonArray ?: return listing("members", emptyList())
        return listing("members", data.mapNotNull { it as? JsonObject }.map { memberSummary(it, full = false) })
    }

    fun fetchMessages(token: String, channelId: String, limit: Any?, before: String, after: String): JsonObject {
        val params = mutableListOf("limit" to discordLimitParam(limit, 50))
        if (before.isNotEmpty()) params.add("before" to before)
        if (after.isNotEmpty()) params.add("after" to after)
        val data = client.discordRequest("GET", "/channels/$channelId/messages", token, params = params) as? JsonArray
            ?: return listing("messages", emptyList())
        return listing("messages", data.mapNotNull { it as? JsonObject }.map { messageSummary(it) })
    }

    fun listPins(token: String, channelId: String): JsonObject {
        val data = client.discordRequest("GET", "/channels/$channelId/pins", token) as? JsonArray
            ?: return listing("pinned_messages", emptyList())
        return listing("pinned_messages", data.mapNotNull { it as? JsonObject }.map { m ->
            val author = m["author"] as? JsonObject ?: JsonObject(emptyMap())
            val content = m["content"]?.jsonPrimitive?.contentOrNull ?: ""
            buildJsonObject {
                put("id", m["id"]?.jsonPrimitive?.contentOrNull)
                put("content", content.take(200))
                put("author", author["username"]?.jsonPrimitive?.contentOrNull)
                put("timestamp", m["timestamp"]?.jsonPrimitive?.contentOrNull)
            }
        })
    }

    fun pinMessage(token: String, channelId: String, messageId: String): JsonObject {
        client.discordRequest("PUT", "/channels/$channelId/pins/$messageId", token)
        return buildJsonObject {
            put("success", true)
            put("message", "Message $messageId pinned.")
        }
    }

    fun unpinMessage(token: String, channelId: String, messageId: String): JsonObject {
        client.discordRequest("DELETE", "/channels/$channelId/pins/$messageId", token)
        return buildJsonObject {
            put("success", true)
            put("message", "Message $messageId unpinned.")
        }
    }

    fun deleteMessage(token: String, channelId: String, messageId: String): JsonObject {
        client.discordRequest("DELETE", "/channels/$channelId/messages/$messageId", token)
        return buildJsonObject {
            put("success", true)
            put("message", "Message $messageId deleted.")
        }
    }

    fun createThread(
        token: String, channelId: String, name: String,
        messageId: String, autoArchiveDuration: Any?
    ): JsonObject {
        val archive = (autoArchiveDuration as? Number)?.toInt() ?: 1440
        val body = buildJsonObject {
            put("name", name)
            put("auto_archive_duration", archive)
            if (messageId.isEmpty()) put("type", 11)
        }
        val path = if (messageId.isEmpty()) {
            "/channels/$channelId/threads"
        } else {
            "/channels/$channelId/messages/$messageId/threads"
        }
        val thread = client.discordRequest("POST", path, token, body = body) as? JsonObject
            ?: JsonObject(emptyMap())
        return buildJsonObject {
            put("success", true)
            put("thread_id", thread["id"]?.jsonPrimitive?.contentOrNull)
            put("name", thread["name"]?.jsonPrimitive?.contentOrNull)
        }
    }

    fun addRole(token: String, guildId: String, userId: String, roleId: String): JsonObject {
        client.discordRequest("PUT", "/guilds/$guildId/members/$userId/roles/$roleId", token)
        return buildJsonObject {
            put("success", true)
            put("message", "Role $roleId added to user $userId.")
        }
    }

    fun removeRole(token: String, guildId: String, userId: String, roleId: String): JsonObject {
        client.discordRequest("DELETE", "/guilds/$guildId/members/$userId/roles/$roleId", token)
        return buildJsonObject {
            put("success", true)
            put("message", "Role $roleId removed from user $userId.")
        }
    }

    /** Action naam → handler (asal `_HANDLERS` table). */
    fun call(action: String, token: String, p: DiscordParams): JsonObject = when (action) {
        "list_guilds" -> listGuilds(token)
        "server_info" -> serverInfo(token, p.guildId)
        "list_channels" -> listChannels(token, p.guildId)
        "channel_info" -> channelInfo(token, p.channelId)
        "list_roles" -> listRoles(token, p.guildId)
        "member_info" -> memberInfo(token, p.guildId, p.userId)
        "search_members" -> searchMembers(token, p.guildId, p.query, p.limit)
        "fetch_messages" -> fetchMessages(token, p.channelId, p.limit, p.before, p.after)
        "list_pins" -> listPins(token, p.channelId)
        "pin_message" -> pinMessage(token, p.channelId, p.messageId)
        "unpin_message" -> unpinMessage(token, p.channelId, p.messageId)
        "delete_message" -> deleteMessage(token, p.channelId, p.messageId)
        "create_thread" -> createThread(token, p.channelId, p.name, p.messageId, p.autoArchiveDuration)
        "add_role" -> addRole(token, p.guildId, p.userId, p.roleId)
        "remove_role" -> removeRole(token, p.guildId, p.userId, p.roleId)
        else -> throw IllegalArgumentException("Unknown action: $action")
    }
}

// -- shared dispatch (asal `_run_discord_action` + tool handlers) --

/** Asal `tool_error` ki bound — 2048 chars + marker (registry `_MAX_TOOL_ERROR_CHARS`). */
const val DISCORD_TOOL_ERROR_MAX_CHARS: Int = 2048
const val DISCORD_TOOL_ERROR_TRUNCATION_MARKER: String = "\u2026 [truncated]"

/** Error text ko Python ki bound me rakho (Discord error body 64 KB tak ho sakta hai). */
fun boundDiscordErrorText(text: String): String =
    if (text.length <= DISCORD_TOOL_ERROR_MAX_CHARS) text
    else text.take(DISCORD_TOOL_ERROR_MAX_CHARS) + DISCORD_TOOL_ERROR_TRUNCATION_MARKER

/** Galti ka envelope — app-standard `ToolJson.error` + Python ke extra fields. */
fun discordError(message: String, extra: Map<String, JsonElement> = emptyMap()): String {
    val obj = buildJsonObject {
        put("success", false)
        put("error", boundDiscordErrorText(message))
        extra.forEach { (k, v) -> put(k, v) }
    }
    return Json.encodeToString(JsonObject.serializer(), obj)
}

/** Dono Discord tools ka shared runner (token + allowlist + dispatch). */
class DiscordActionRunner(
    private val client: DiscordClient,
    private val actions: DiscordActions = DiscordActions(client),
    /** Config se `discord.server_actions` padho; null = koi allowlist nahi. */
    private val loadAllowedActions: () -> List<String>? = { null },
    /** Token client se hi aata hai (ek hi source) — HermesApp keyStore deta hai. */
    private val tokenProvider: () -> String? = { client.botToken() }
) {
    fun isAvailable(): Boolean = client.checkRequirements()

    fun allowedActions(): List<String>? = loadAllowedActions()

    /** Nonblocking detection se caps lo (schema ke liye; fail par permissive). */
    fun capsForSchema(): DiscordCapabilities {
        val token = tokenProvider()?.trim().orEmpty()
        return if (token.isEmpty()) DiscordCapabilities.PERMISSIVE
        else client.detectCapabilitiesNonblocking(token)
    }

    /** Dikhne wale actions is tool ke liye (subset + caps + allowlist). */
    fun availableActions(subset: Set<String>): List<String> {
        val caps = capsForSchema()
        return availableDiscordActions(caps, allowedActions()).filter { it in subset }
    }

    /** Schema banao (asal `_get_dynamic_schema` — bina token ke null, tool gir jata hai). */
    fun schema(toolName: String, subset: Set<String>): JsonObject? {
        if (tokenProvider()?.trim().isNullOrEmpty()) return null
        val caps = capsForSchema()
        val actions = availableDiscordActions(caps, allowedActions()).filter { it in subset }
        return buildDiscordSchema(actions, caps, toolName)
    }

    /**
     * Asal `_run_discord_action` — token → action jaanch → allowlist →
     * required params → call → galti handling. `toolLabel` = tool ka naam
     * (sandesh me aata hai, jaise asal `tool_label`).
     */
    fun run(toolLabel: String, validActions: Set<String>, args: JsonObject): String {
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: ""
        val token = tokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return discordError("DISCORD_BOT_TOKEN not configured.")
        }
        if (action !in validActions) {
            return discordError(
                "Unknown action: $action",
                mapOf(
                    // Asal valid_actions dict manifest kram me hota hai —
                    // available_actions bhi wahi kram rakhta hai.
                    "available_actions" to JsonArray(
                        DISCORD_ACTION_MANIFEST.map { it.name }
                            .filter { it in validActions }
                            .map { JsonPrimitive(it) }
                    )
                )
            )
        }
        val allowlist = allowedActions()
        if (allowlist != null && action !in allowlist) {
            val allowedText = if (allowlist.isEmpty()) "<none>" else allowlist.joinToString(", ")
            return discordError(
                "Action '$action' is disabled by config (discord.server_actions). " +
                    "Allowed: $allowedText"
            )
        }
        val params = DiscordParams(
            guildId = args["guild_id"]?.jsonPrimitive?.contentOrNull ?: "",
            channelId = args["channel_id"]?.jsonPrimitive?.contentOrNull ?: "",
            userId = args["user_id"]?.jsonPrimitive?.contentOrNull ?: "",
            roleId = args["role_id"]?.jsonPrimitive?.contentOrNull ?: "",
            messageId = args["message_id"]?.jsonPrimitive?.contentOrNull ?: "",
            query = args["query"]?.jsonPrimitive?.contentOrNull ?: "",
            name = args["name"]?.jsonPrimitive?.contentOrNull ?: "",
            limit = args["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 50,
            before = args["before"]?.jsonPrimitive?.contentOrNull ?: "",
            after = args["after"]?.jsonPrimitive?.contentOrNull ?: "",
            autoArchiveDuration = args["auto_archive_duration"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1440
        )
        val missing = (DISCORD_REQUIRED_PARAMS[action] ?: emptyList()).filter { required ->
            val value: Any? = when (required) {
                "guild_id" -> params.guildId
                "channel_id" -> params.channelId
                "user_id" -> params.userId
                "role_id" -> params.roleId
                "message_id" -> params.messageId
                "query" -> params.query
                "name" -> params.name
                else -> null
            }
            (value as? String).isNullOrEmpty()
        }
        if (missing.isNotEmpty()) {
            return discordError("Missing required parameters for '$action': ${missing.joinToString(", ")}")
        }
        return try {
            val result = actions.call(action, token, params)
            Json.encodeToString(JsonObject.serializer(), result)
        } catch (e: DiscordApiError) {
            val msg = if (e.status == 403) enrichDiscord403(action, e.body)
            else "Discord API error ${e.status}: ${e.body}"
            discordError(msg)
        } catch (e: Exception) {
            discordError("Unexpected error: ${e.message ?: e::class.simpleName}")
        }
    }
}

/** `discord` — core trio (fetch_messages, search_members, create_thread). */
class DiscordCoreTool(private val runner: DiscordActionRunner) : ToolHandler {
    override val name: String = "discord"
    override val description: String = DISCORD_TOOL_DESCRIPTIONS["discord"]!!.first
    override val schemaJson: String = runner.schema("discord", DISCORD_CORE_ACTIONS)
        ?.let { Json.encodeToString(JsonObject.serializer(), it) } ?: "{}"
    override val toolsets: Set<String> = setOf("discord")
    override fun isAvailable(): Boolean =
        runner.isAvailable() && runner.availableActions(DISCORD_CORE_ACTIONS).isNotEmpty()
    override suspend fun execute(argsJson: String): String =
        runner.run("discord", DISCORD_CORE_ACTIONS, ToolJson.parseArgs(argsJson))
}

/** `discord_admin` — baaki 12 actions (guild/channel/role/pin management). */
class DiscordAdminTool(private val runner: DiscordActionRunner) : ToolHandler {
    private val adminActions: Set<String> =
        DISCORD_ACTION_MANIFEST.map { it.name }.toSet() - DISCORD_CORE_ACTIONS
    override val name: String = "discord_admin"
    override val description: String = DISCORD_TOOL_DESCRIPTIONS["discord_admin"]!!.first
    override val schemaJson: String = runner.schema("discord_admin", adminActions)
        ?.let { Json.encodeToString(JsonObject.serializer(), it) } ?: "{}"
    override val toolsets: Set<String> = setOf("discord_admin")
    override fun isAvailable(): Boolean =
        runner.isAvailable() && runner.availableActions(adminActions).isNotEmpty()
    override suspend fun execute(argsJson: String): String =
        runner.run("discord_admin", adminActions, ToolJson.parseArgs(argsJson))
}

/** Dono Discord tools — HermesApp ki tool registration ke liye. */
object DiscordTools {
    /** Client banao (production: OkHttp + Settings token + disk cache). */
    fun createClient(
        keyStore: ProviderKeyStore? = null,
        hermesHome: File? = null,
        http: DiscordHttp? = null,
        tokenProvider: (() -> String?)? = null
    ): DiscordClient {
        val transport = http ?: OkHttpDiscordHttp()
        return DiscordClient(
            tokenProvider = tokenProvider
                ?: { keyStore?.getApiKey(DISCORD_BOT_TOKEN_SLOT) },
            http = transport,
            hermesHome = hermesHome
        )
    }

    fun all(runner: DiscordActionRunner): List<ToolHandler> =
        listOf(DiscordCoreTool(runner), DiscordAdminTool(runner))

    fun all(client: DiscordClient): List<ToolHandler> = all(DiscordActionRunner(client))
}
